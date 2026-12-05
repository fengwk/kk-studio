#!/usr/bin/env bash

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$SCRIPT_DIR/../../lib/repo-root.sh"
resolve_repo_root "$SCRIPT_DIR"
source "$SCRIPT_DIR/../../lib/compose-stack.sh"
source "$SCRIPT_DIR/../../lib/toolchain.sh"
COMPOSE_FILE="$REPO_ROOT/deploy/test/compose.yaml"
PROJECT_NAME=${RELIABILITY_PROJECT_NAME:-kk-studio-reliability}
source "$SCRIPT_DIR/../e2e/lib/stack-bind.sh"
COMPOSE=(docker compose --project-name "$PROJECT_NAME" --file "$COMPOSE_FILE")
SYNC_MINIMAX_CREDENTIALS="$REPO_ROOT/scripts/dev/verify/reliability/sync-minimax-credentials.mjs"
RELIABILITY_APP_PORT=${RELIABILITY_APP_PORT:-18091}
RELIABILITY_MINIO_PORT=${RELIABILITY_MINIO_PORT:-19002}
RELIABILITY_INGRESS_PORT=${RELIABILITY_INGRESS_PORT:-18443}
RELIABILITY_ENV_NAME=${RELIABILITY_ENV_NAME:-docker-reliability}
APP_URL="http://127.0.0.1:$RELIABILITY_APP_PORT"
CONTAINER_HTTPS_ORIGIN=https://daemon-ingress:8443
TMP_DIR=
UP_OWNED_STACK=false
TLS_CREATED=false

export PROJECT_NAME COMPOSE_PROFILES=reliability
export RELIABILITY_APP_PORT RELIABILITY_MINIO_PORT RELIABILITY_INGRESS_PORT RELIABILITY_ENV_NAME
RELIABILITY_DAEMON_UID=10001
RELIABILITY_DAEMON_GID=10001
export RELIABILITY_DAEMON_UID RELIABILITY_DAEMON_GID

cleanup() {
  local status=$?
  if [ -n "$TMP_DIR" ] && [ -d "$TMP_DIR" ]; then
    rm -rf "$TMP_DIR"
  fi
  if [ "$status" -ne 0 ]; then
    if [ "$UP_OWNED_STACK" = true ]; then
      compose ps -a >&2 || true
      compose logs --no-color >&2 || true
      compose down --volumes --remove-orphans >/dev/null 2>&1 || true
    fi
    if [ "$TLS_CREATED" = true ]; then
      stack_delete_tls || true
    fi
  fi
  return "$status"
}
trap cleanup EXIT

step() {
  printf '==> %s\n' "$*"
}

die() {
  printf 'ERROR: %s\n' "$*" >&2
  exit 1
}

compose() {
  "${COMPOSE[@]}" "$@"
}

stack_tls_path

usage() {
  cat <<'EOF'
Usage: scripts/dev/verify/reliability/stack.sh <command> [arguments]

Commands:
  up [--skip-build] [--sync-minimax]
      Build and start the isolated stack, bind the named Environment through the local TLS ingress,
      and wait for daemon READY. MiniMax credentials are synchronized only when explicitly requested.
  snapshot
      Copy clean snapshots from the non-empty PI_ANCHOR and PI_BASE_ANCHOR
      Git worktrees into the named volume.
  case-reset <case-id> <pi|pi-base>
      Replace one writable case clone from the selected volume snapshot.
  case-deps <case-id>
      Run npm ci for one case in an ephemeral egress-enabled helper container.
  inspect
      Fail-closed isolation, runtime-tooling, and Environment READY checks
      (the frozen Node runtime is the only Node, and no JRE is present).
  tool-smoke
      Run direct Node find/grep/bash smoke assertions inside the Daemon image.
  logs [postgres|app|workspace-init|daemon ...]
      Print the last RELIABILITY_LOG_TAIL lines (default 200).
  status
      Print service state and the public Environment status without commands/env.
  down [--volumes]
      Stop this Compose project. Add --volumes for complete project data cleanup.
  help
      Show this help without contacting Docker.

Environment:
  RELIABILITY_PROJECT_NAME=name
      Override the Compose project name (default: kk-studio-reliability).
  RELIABILITY_APP_IMAGE / RELIABILITY_DAEMON_IMAGE
      Use prebuilt images with up --skip-build.
  PI_ANCHOR=/path/to/pi
  PI_BASE_ANCHOR=/path/to/pi-base
EOF
}

assert_safe_config() {
  local config
  config=$(compose config)
  if grep -Eq 'TEST_MINIMAX|MINIMAX_(API_KEY|BASE_URL)' <<<"$config"; then
    die "expanded reliability Compose config contains a forbidden credential field"
  fi
  if ! grep -Fq "source: $STACK_TLS_DIR/ca.crt" <<<"$config" \
    || ! grep -Fq 'target: /run/kk-studio-ca/ca.crt' <<<"$config" \
    || ! grep -Fq 'target: /workspace' <<<"$config" \
    || ! grep -Eq 'source: [^[:space:]]*daemon-workspace' <<<"$config"; then
    die "expanded reliability Compose config must include the named daemon workspace and its read-only CA trust file"
  fi
}

daemon_container_id() {
  local container_id
  container_id=$(compose ps --quiet daemon)
  [ -n "$container_id" ] || die "daemon container is not running; run 'up' first"
  printf '%s\n' "$container_id"
}

wait_app() {
  stack_wait_http "$APP_URL/actuator/health" "app health" 180
  step "app healthy at $APP_URL"
}

studio_cookie() {
  node --input-type=module -e '
    const { loginStudio } = await import(process.argv[1]);
    process.stdout.write(await loginStudio(process.argv[2]));
  ' "$SCRIPT_DIR/../e2e/lib/http.mjs" "$APP_URL"
}

environment_status() {
  local cookie=$1
  printf 'Cookie: %s\n' "$cookie" \
    | curl -fsS -H @- "$APP_URL/api/platform/environments" \
    | node "$REPO_ROOT/scripts/dev/verify/reliability/stack-probe.mjs" environment-status "$RELIABILITY_ENV_NAME"
}

environment_is_ready() {
  local cookie=$1
  printf 'Cookie: %s\n' "$cookie" \
    | curl -fsS -H @- "$APP_URL/api/platform/environments" \
    | node "$REPO_ROOT/scripts/dev/verify/reliability/stack-probe.mjs" environment-ready "$RELIABILITY_ENV_NAME"
}

print_environment_status() {
  local cookie=$1
  environment_status "$cookie"
}

wait_environment() {
  local cookie=$1 attempt status
  for ((attempt = 1; attempt <= ${RELIABILITY_WAIT_ATTEMPTS:-180}; attempt++)); do
    if environment_is_ready "$cookie" >/dev/null 2>&1; then
      print_environment_status "$cookie"
      return 0
    fi
    status=$(environment_status "$cookie" 2>/dev/null || true)
    sleep 1
  done
  die "timed out waiting for Environment READY: $RELIABILITY_ENV_NAME (last status='${status:-unknown}')"
}

up_stack() {
  local skip_build=false sync_minimax=false arg cookie
  while [ "$#" -gt 0 ]; do
    arg=$1
    shift
    case "$arg" in
      --skip-build) skip_build=true ;;
      --sync-minimax) sync_minimax=true ;;
      *) die "unknown up option: $arg" ;;
    esac
  done

  # The bind helper also checks Docker locally; keep the named command check visible to this CLI.
  require_cmd docker
  stack_check_local_docker
  require_cmd curl
  require_cmd node
  if [ -n "$(compose ps --all --quiet 2>/dev/null)" ]; then
    die "Compose project $PROJECT_NAME already has containers; inspect it or select another RELIABILITY_PROJECT_NAME"
  fi

  stack_create_tls
  TLS_CREATED=true
  export STACK_TLS_DIR
  assert_safe_config

  if [ "$skip_build" = false ]; then
    step "building reliability app and daemon images"
    compose build reliability-app daemon
  else
    step "skipping app/daemon image builds (--skip-build)"
  fi

  UP_OWNED_STACK=true
  step "starting reliability app and TLS ingress"
  compose up --detach reliability-app daemon-ingress
  wait_app
  step "initializing private daemon workspace"
  compose up workspace-init

  step "binding Environment $RELIABILITY_ENV_NAME through $CONTAINER_HTTPS_ORIGIN"
  stack_bind_environment "https://127.0.0.1:$RELIABILITY_INGRESS_PORT" daemon "$CONTAINER_HTTPS_ORIGIN" "$RELIABILITY_ENV_NAME"

  step "starting reliability daemon"
  compose up --detach daemon
  cookie=$(studio_cookie)
  wait_environment "$cookie"

  if [ "$sync_minimax" = true ] \
    && { [ -n "${TEST_MINIMAX_BASE_URL:-}" ] || [ -n "${TEST_MINIMAX_API_KEY:-}" ]; }; then
    step "synchronizing requested MiniMax credentials (secret values are never printed)"
    node "$SYNC_MINIMAX_CREDENTIALS" --backend-url "$APP_URL"
  fi
  UP_OWNED_STACK=false
  TLS_CREATED=false
  step "reliability stack is ready at $APP_URL"
}

require_clean_anchor() {
  local source=$1
  local label=$2
  [ -d "$source" ] || die "$label anchor does not exist: $source"
  [ "$(git -C "$source" rev-parse --is-inside-work-tree 2>/dev/null || true)" = "true" ] \
    || die "$label anchor is not a Git worktree: $source"
  if [ -n "$(git -C "$source" status --porcelain)" ]; then
    die "$label anchor is dirty; commit/stash/remove changes before snapshot: $source"
  fi
}

require_snapshot_anchors() {
  [ -n "${PI_ANCHOR-}" ] \
    || die "snapshot requires non-empty PI_ANCHOR (set it to the pi Git worktree path)"
  [ -n "${PI_BASE_ANCHOR-}" ] \
    || die "snapshot requires non-empty PI_BASE_ANCHOR (set it to the pi-base Git worktree path)"
}

remove_remotes() {
  local repository=$1
  local remote
  while IFS= read -r remote; do
    if [ -n "$remote" ]; then
      git -C "$repository" remote remove "$remote"
    fi
  done < <(git -C "$repository" remote)
}

clone_anchor() {
  local source=$1
  local destination=$2
  local expected_sha=$3
  local actual_sha
  git clone --quiet --no-local --no-hardlinks -- "$source" "$destination"
  actual_sha=$(git -C "$destination" rev-parse HEAD)
  [ "$actual_sha" = "$expected_sha" ] \
    || die "snapshot clone HEAD mismatch: expected $expected_sha, got $actual_sha"
  git -C "$destination" checkout --quiet -B reliability-baseline "$expected_sha"
  remove_remotes "$destination"
  [ -z "$(git -C "$destination" remote)" ] || die "failed to remove snapshot remotes: $destination"
  [ -z "$(git -C "$destination" status --porcelain)" ] \
    || die "temporary snapshot clone is unexpectedly dirty: $destination"
}

snapshot_anchors() {
  require_snapshot_anchors
  require_cmd docker
  require_cmd git
  require_cmd mktemp
  require_cmd tar
  daemon_container_id >/dev/null

  local pi_source="$PI_ANCHOR"
  local pi_base_source="$PI_BASE_ANCHOR"
  local pi_sha_before pi_base_sha_before

  require_clean_anchor "$pi_source" pi
  require_clean_anchor "$pi_base_source" pi-base
  pi_sha_before=$(git -C "$pi_source" rev-parse HEAD)
  pi_base_sha_before=$(git -C "$pi_base_source" rev-parse HEAD)

  TMP_DIR=$(mktemp -d)
  clone_anchor "$pi_source" "$TMP_DIR/pi" "$pi_sha_before"
  clone_anchor "$pi_base_source" "$TMP_DIR/pi-base" "$pi_base_sha_before"

  [ "$(git -C "$pi_source" rev-parse HEAD)" = "$pi_sha_before" ] \
    || die "pi anchor HEAD changed while preparing snapshot"
  [ "$(git -C "$pi_base_source" rev-parse HEAD)" = "$pi_base_sha_before" ] \
    || die "pi-base anchor HEAD changed while preparing snapshot"
  require_clean_anchor "$pi_source" pi
  require_clean_anchor "$pi_base_source" pi-base

  step "copying detached Git snapshots into the daemon named volume"
  tar -C "$TMP_DIR" -cf - pi pi-base \
    | compose exec --no-TTY --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" daemon bash -c '
set -euo pipefail
next=/workspace/anchors.next
previous=/workspace/anchors.previous
rm -rf "$next" "$previous"
mkdir -p "$next"
tar -xf - -C "$next"
if [ -e /workspace/anchors ]; then
  mv /workspace/anchors "$previous"
fi
if mv "$next" /workspace/anchors; then
  rm -rf "$previous"
else
  if [ -e "$previous" ]; then
    mv "$previous" /workspace/anchors
  fi
  exit 1
fi
'

  local pi_volume_sha pi_base_volume_sha
  pi_volume_sha=$(compose exec --no-TTY --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" daemon \
    git -C /workspace/anchors/pi rev-parse HEAD)
  pi_base_volume_sha=$(compose exec --no-TTY --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" daemon \
    git -C /workspace/anchors/pi-base rev-parse HEAD)
  [ "$pi_volume_sha" = "$pi_sha_before" ] \
    || die "pi volume snapshot HEAD mismatch: expected $pi_sha_before, got $pi_volume_sha"
  [ "$pi_base_volume_sha" = "$pi_base_sha_before" ] \
    || die "pi-base volume snapshot HEAD mismatch: expected $pi_base_sha_before, got $pi_base_volume_sha"

  require_clean_anchor "$pi_source" pi
  require_clean_anchor "$pi_base_source" pi-base
  [ "$(git -C "$pi_source" rev-parse HEAD)" = "$pi_sha_before" ] \
    || die "pi anchor HEAD changed during snapshot"
  [ "$(git -C "$pi_base_source" rev-parse HEAD)" = "$pi_base_sha_before" ] \
    || die "pi-base anchor HEAD changed during snapshot"

  rm -rf "$TMP_DIR"
  TMP_DIR=
  printf 'anchor=pi baseline_sha=%s path=/workspace/anchors/pi\n' "$pi_sha_before"
  printf 'anchor=pi-base baseline_sha=%s path=/workspace/anchors/pi-base\n' "$pi_base_sha_before"
}

validate_case_id() {
  local case_id=$1
  [[ "$case_id" =~ ^[a-z0-9][a-z0-9-]{0,63}$ ]] \
    || die "invalid case id '$case_id' (expected ^[a-z0-9][a-z0-9-]{0,63}$)"
}

reset_case() {
  local case_id=${1-}
  local anchor=${2-}
  [ -n "$case_id" ] && [ -n "$anchor" ] \
    || die "case-reset requires <case-id> <pi|pi-base>"
  validate_case_id "$case_id"
  case "$anchor" in
    pi | pi-base) ;;
    *) die "invalid anchor '$anchor' (expected pi or pi-base)" ;;
  esac

  require_cmd docker
  daemon_container_id >/dev/null
  compose exec --no-TTY --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" daemon bash -s -- "$case_id" "$anchor" <<'EOF'
set -euo pipefail
case_id=$1
anchor=$2
source="/workspace/anchors/$anchor"
target="/workspace/cases/$case_id"
next="/workspace/cases/.${case_id}.next"
previous="/workspace/cases/.${case_id}.previous"

git -C "$source" rev-parse --is-inside-work-tree >/dev/null 2>&1 \
  || { echo "ERROR: snapshot anchor is missing: $source" >&2; exit 1; }
mkdir -p /workspace/cases
rm -rf "$next" "$previous"
git clone --quiet --no-local -- "$source" "$next"
while IFS= read -r remote; do
  if [ -n "$remote" ]; then
    git -C "$next" remote remove "$remote"
  fi
done < <(git -C "$next" remote)
[ -z "$(git -C "$next" remote)" ]
[ -z "$(git -C "$next" status --porcelain)" ]
baseline_sha=$(git -C "$next" rev-parse HEAD)
touch "$next/.reliability-write-check"
rm "$next/.reliability-write-check"

if [ -e "$target" ]; then
  mv "$target" "$previous"
fi
if mv "$next" "$target"; then
  rm -rf "$previous"
else
  if [ -e "$previous" ]; then
    mv "$previous" "$target"
  fi
  exit 1
fi
printf 'case_path=%s baseline_sha=%s anchor=%s\n' "$target" "$baseline_sha" "$anchor"
EOF
}

install_case_dependencies() {
  local case_id=${1-}
  [ -n "$case_id" ] || die "case-deps requires <case-id>"
  validate_case_id "$case_id"
  require_cmd docker

  local container_id image_id workspace_volume network_name
  container_id=$(daemon_container_id)
  image_id=$(docker inspect --format '{{.Image}}' "$container_id")
  workspace_volume=$(docker inspect "$container_id" | node "$REPO_ROOT/scripts/dev/verify/reliability/stack-probe.mjs" workspace-volume)
  network_name="${PROJECT_NAME}_app-ingress"
  docker network inspect "$network_name" >/dev/null 2>&1 \
    || die "reliability egress network is missing: $network_name"
  compose exec --no-TTY --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" daemon bash -s -- "$case_id" <<'EOF'
set -euo pipefail
case_id=$1
test -d "/workspace/cases/$case_id" \
  || { echo "ERROR: case is missing: /workspace/cases/$case_id" >&2; exit 1; }
mkdir -p /workspace/.reliability-home /workspace/.npm-cache
EOF

  step "installing dependencies for case=$case_id in an ephemeral helper"
  docker run --rm --init \
    --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" \
    --network "$network_name" \
    --mount "type=volume,src=$workspace_volume,dst=/workspace" \
    --workdir "/workspace/cases/$case_id" \
    --env HOME=/workspace/.reliability-home \
    --env NPM_CONFIG_CACHE=/workspace/.npm-cache \
    --env NPM_CONFIG_AUDIT=false \
    --env NPM_CONFIG_FUND=false \
    --entrypoint /bin/bash \
    "$image_id" \
    -lc 'npm ci'
}

inspect_stack() {
  require_cmd docker
  require_cmd curl
  require_cmd node
  assert_safe_config

  local container_id uid cookie
  container_id=$(daemon_container_id)
  uid=$(compose exec --no-TTY --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" daemon id -u)
  [[ "$uid" =~ ^[0-9]+$ ]] || die "daemon uid is not numeric"
  [ "$uid" -ne 0 ] || die "daemon is running as root"
  printf 'daemon_uid=%s\n' "$uid"

  docker inspect "$container_id" | STACK_TLS_DIR="$STACK_TLS_DIR" node "$REPO_ROOT/scripts/dev/verify/reliability/stack-probe.mjs" daemon-mount

  compose exec --no-TTY --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" daemon bash -c '
set -euo pipefail
for command in rg fd; do
  if command -v "$command" >/dev/null 2>&1; then
    echo "ERROR: forbidden command is present: $command" >&2
    exit 1
  fi
done
for command in node npm git bash; do
  command -v "$command" >/dev/null 2>&1 \
    || { echo "ERROR: required command is missing: $command" >&2; exit 1; }
done
test -w /workspace
# PATH 上的 node 必须就是发行目录里冻结的运行时（也是唯一一份 Node），不是镜像另装的一套。
frozen=/opt/kk-studio/daemon/runtime/code-server/lib/node
[ -x "$frozen" ] || { echo "ERROR: frozen runtime is missing: $frozen" >&2; exit 1; }
[ "$(readlink -f "$(command -v node)")" = "$(readlink -f "$frozen")" ] \
  || { echo "ERROR: node on PATH is not the frozen runtime" >&2; exit 1; }
daemon=/opt/kk-studio/daemon/kk-cli
[ -x "$daemon" ] || { echo "ERROR: Daemon executable is missing: $daemon" >&2; exit 1; }
[ -f /opt/kk-studio/daemon/runtime/code-server/out/node/entry.js ] \
  || { echo "ERROR: code-server runtime entry is missing" >&2; exit 1; }
"$daemon" daemon check "$KK_STUDIO_DAEMON_ENVIRONMENT_NAME" --card-root /workspace/.kk-studio/environments
command -v java >/dev/null 2>&1 && { echo "ERROR: the daemon image must not ship a JRE" >&2; exit 1; }
printf "go-daemon=ready rg=absent fd=absent jre=absent workspace_writable=true\n"
node --version
npm --version
git --version
bash --version | head -n 1
'
  cookie=$(studio_cookie)
  environment_is_ready "$cookie" || die "authenticated Environment API does not show READY"
  print_environment_status "$cookie"
  step "isolation inspection passed"
}

smoke_tools() {
  require_cmd docker
  local container_id
  container_id=$(daemon_container_id)
  step "running Daemon CLI smoke inside the Daemon image"
  docker exec --interactive --user "$RELIABILITY_DAEMON_UID:$RELIABILITY_DAEMON_GID" \
    "$container_id" /opt/kk-studio/daemon/kk-cli \
    daemon check "$RELIABILITY_ENV_NAME" --card-root /workspace/.kk-studio/environments
}

safe_status() {
  compose ps --format json | node "$REPO_ROOT/scripts/dev/verify/reliability/stack-probe.mjs" compose-status
}

status_stack() {
  require_cmd docker
  require_cmd node
  safe_status
  if command -v curl >/dev/null 2>&1 \
    && curl -fsS "$APP_URL/actuator/health" >/dev/null 2>&1; then
    local cookie
    cookie=$(studio_cookie)
    print_environment_status "$cookie"
  fi
}

logs_stack() {
  require_cmd docker
  local service
  local -a services=()
  for service in "$@"; do
    case "$service" in
      postgres | app) services+=("reliability-$service") ;;
      workspace-init | daemon) services+=("$service") ;;
      *) die "invalid service '$service'" ;;
    esac
  done
  compose logs --no-color --tail "${RELIABILITY_LOG_TAIL:-200}" "${services[@]}"
}

down_stack() {
  stack_check_local_docker
  # 与 up 不同，down 只要求 docker CLI：不为单条清理命令额外探测 daemon/Compose 状态。
  require_cmd docker
  case "${1-}" in
    "")
      stack_down false
      ;;
    --volumes)
      stack_down true
      stack_delete_tls
      ;;
    *)
      die "down accepts only optional --volumes"
      ;;
  esac
}

command=${1:-help}
if [ "$#" -gt 0 ]; then
  shift
fi

case "$command" in
  up)
    up_stack "$@"
    ;;
  snapshot)
    [ "$#" -eq 0 ] || die "snapshot accepts no arguments"
    snapshot_anchors
    ;;
  case-reset)
    [ "$#" -eq 2 ] || die "case-reset requires <case-id> <pi|pi-base>"
    reset_case "$@"
    ;;
  case-deps)
    [ "$#" -eq 1 ] || die "case-deps requires <case-id>"
    install_case_dependencies "$@"
    ;;
  inspect)
    [ "$#" -eq 0 ] || die "inspect accepts no arguments"
    inspect_stack
    ;;
  tool-smoke)
    [ "$#" -eq 0 ] || die "tool-smoke accepts no arguments"
    smoke_tools
    ;;
  logs)
    logs_stack "$@"
    ;;
  tls-ca)
    [ -f "$STACK_TLS_DIR/ca.crt" ] || die 'no running reliability test CA'
    printf '%s\n' "$STACK_TLS_DIR/ca.crt"
    ;;
  status)
    [ "$#" -eq 0 ] || die "status accepts no arguments"
    status_stack
    ;;
  down)
    [ "$#" -le 1 ] || die "down accepts only optional --volumes"
    down_stack "$@"
    ;;
  help | --help | -h)
    [ "$#" -eq 0 ] || die "help accepts no arguments"
    usage
    ;;
  *)
    usage >&2
    die "unknown command: $command"
    ;;
esac
