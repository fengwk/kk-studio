#!/usr/bin/env bash
# scripts/dev/verify/e2e/distributed.sh — 双节点分布式测试栈单一生命周期入口
#
# 子命令：
#   up          构建镜像（app/daemon 可跳过）、启动完整栈并等待 health/READY
#   status      打印容器、两个 App health 与 Environment 状态
#   logs        打印容器日志（默认全部服务，可用参数过滤）
#   disconnect-db-a|reconnect-db-a
#               对 app-a 的 node-a-db 网络做幂等 disconnect/reconnect 故障注入；
#               daemon-a 网络与 workspace 不受影响
#   verify      静态验证 Compose config 与网络不变量（不启动容器）
#   down        停止并删除容器与网络；--volumes 连数据卷一起删除
#
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$SCRIPT_DIR/../../lib/repo-root.sh"
resolve_repo_root "$SCRIPT_DIR"
source "$SCRIPT_DIR/../../lib/compose-stack.sh"
source "$SCRIPT_DIR/lib/studio-auth.sh"
source "$SCRIPT_DIR/lib/stack-bind.sh"
# Compose 与运行时资产属于 deploy/；本脚本只做宿主生命周期编排。
PROJECT_NAME=z0-distributed-stack
COMPOSE_FILE="$REPO_ROOT/deploy/distributed/compose.yaml"
COMPOSE=(docker compose -p "$PROJECT_NAME" -f "$COMPOSE_FILE" -f "$SCRIPT_DIR/distributed-fixtures.yaml")

compose() {
  "${COMPOSE[@]}" "$@"
}

DISTRIBUTED_APP_A_PORT=${DISTRIBUTED_APP_A_PORT:-18082}
DISTRIBUTED_APP_B_PORT=${DISTRIBUTED_APP_B_PORT:-18083}
APP_A_URL="http://127.0.0.1:$DISTRIBUTED_APP_A_PORT"
APP_B_URL="http://127.0.0.1:$DISTRIBUTED_APP_B_PORT"
DISTRIBUTED_ENV_A_NAME=${DISTRIBUTED_ENV_A_NAME:-distributed-a}
DISTRIBUTED_ENV_B_NAME=${DISTRIBUTED_ENV_B_NAME:-distributed-b}
DISTRIBUTED_ENV_C_NAME=${DISTRIBUTED_ENV_C_NAME:-distributed-c}
DISTRIBUTED_DAEMON_UID=${DISTRIBUTED_DAEMON_UID:-10001}
DISTRIBUTED_DAEMON_GID=${DISTRIBUTED_DAEMON_GID:-10001}
export DISTRIBUTED_APP_A_PORT DISTRIBUTED_APP_B_PORT DISTRIBUTED_ENV_A_NAME DISTRIBUTED_ENV_B_NAME DISTRIBUTED_ENV_C_NAME
export DISTRIBUTED_DAEMON_UID DISTRIBUTED_DAEMON_GID

SERVICES=(postgres minio minio-init http-mock app-a app-b workspace-init daemon-a daemon-b daemon-ingress daemon-c)

usage() {
  cat <<'EOF'
Usage: scripts/dev/verify/e2e/distributed.sh <command> [arguments]

Commands:
  up [--skip-build]      Build images, start the stack and wait for both daemon READY projections.
                         Binds the seeded environments through the apps and starts private daemons.
                         --skip-build skips app/daemon image builds.
  status                 Print container state, both app health endpoints and
                         the public Environment projections.
  logs [services...]     Print the last DISTRIBUTED_LOG_TAIL lines (default 200).
                         Without arguments all services are included.
  disconnect-db-a        Idempotently disconnect app-a from the shared node-a-db
                         network (DB fault injection). daemon-a is untouched.
  reconnect-db-a         Idempotently reconnect app-a to node-a-db.
  stop-app-a|stop-app-b  Gracefully stop app-a or app-b via SIGTERM.
  start-app-a|start-app-b Start app-a or app-b and wait for health.
  kill-app-a|kill-app-b  Force kill app-a or app-b via SIGKILL.
  crash-restart-daemon-c Force-kill daemon-c and start a fresh process with an empty runtime journal.
  replace-daemon-b      Stop B and bind/start Environment B in C's test workspace.
  restore-daemon-b      Restore the original B and C test services.
  verify                 Validate Compose config and network invariants without
                         starting any container.
  down [--volumes]       Remove containers and networks; add --volumes to drop
                         the PostgreSQL/MinIO/daemon workspace volumes and temporary TLS.
  tls-ca                 Print the temporary CA certificate path used by the distributed stack.
  help                   Show this help.
EOF
}

step() {
  printf '==> %s\n' "$*"
}

die() {
  printf 'ERROR: %s\n' "$*" >&2
  exit 1
}

refuse_existing_project_resources() {
  local resource
  for resource in \
    "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT_NAME")" \
    "$(docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT_NAME")" \
    "$(docker network ls -q --filter "label=com.docker.compose.project=$PROJECT_NAME")"; do
    if [ -n "$resource" ]; then
      die "Compose project $PROJECT_NAME already has resources; inspect or explicitly tear it down before starting a new run"
    fi
  done
}

cleanup_failed_up() {
  local status=$1
  if [ "$status" -ne 0 ]; then
    step "Distributed startup failed; collecting diagnostics and removing this run"
    stack_diagnose
    stack_down true || true
    stack_delete_tls || true
  fi
  return "$status"
}

build_images() {
  local revision worktree_status
  revision=$(git -C "$REPO_ROOT" rev-parse HEAD)
  worktree_status=$(git -C "$REPO_ROOT" status --porcelain --untracked-files=normal)
  if [ -n "$worktree_status" ]; then
    # A dirty build must not qualify for reuse when the worktree is cleaned at the same HEAD.
    revision=""
  fi
  step "Building app image"
  docker build \
    --file "$REPO_ROOT/deploy/local/Dockerfile" \
    --label "org.opencontainers.image.revision=$revision" \
    --tag "${DISTRIBUTED_APP_IMAGE:-kk-studio-app:distributed}" \
    --build-arg "KK_STUDIO_BUILD_HTTP_PROXY=${KK_STUDIO_BUILD_HTTP_PROXY:-}" \
    --build-arg "KK_STUDIO_BUILD_HTTPS_PROXY=${KK_STUDIO_BUILD_HTTPS_PROXY:-}" \
    --build-arg "KK_STUDIO_BUILD_NO_PROXY=${KK_STUDIO_BUILD_NO_PROXY:-}" \
    --build-arg "KK_STUDIO_MAVEN_BUILD_OPTS=${KK_STUDIO_MAVEN_BUILD_OPTS:-}" \
    "$REPO_ROOT"
  step "Building daemon image"
  docker build \
    --file "$REPO_ROOT/deploy/reliability/daemon.Dockerfile" \
    --label "org.opencontainers.image.revision=$revision" \
    --tag "${DISTRIBUTED_DAEMON_IMAGE:-kk-cli:distributed}" \
    "$REPO_ROOT"
}

wait_http() {
  local url=$1
  local name=$2
  stack_wait_http "$url" "$name" "${DISTRIBUTED_WAIT_ATTEMPTS:-120}"
}

environment_status() {
  local app_url=$1
  local env_name=$2
  e2e_studio_get "$3" "$app_url/api/platform/environments" 2>/dev/null | node "$SCRIPT_DIR/lib/json-probe.mjs" environment-status "$env_name"
}

wait_environment_ready() {
  local app_url=$1
  local env_name=$2
  local node_label=$3
  local cookie attempt status
  cookie=$(e2e_studio_login "$app_url")
  for attempt in $(seq 1 "${DISTRIBUTED_WAIT_ATTEMPTS:-120}"); do
    status=$(environment_status "$app_url" "$env_name" "$cookie" || true)
    if [ "$status" = READY ]; then
      step "node $node_label environment $env_name READY"
      return
    fi
    sleep 1
  done
  die "node $node_label environment $env_name not READY (last status='$status')"
}

cmd_up() {
  local skip_build=false
  if [ "${1:-}" = "--skip-build" ]; then
    skip_build=true
  elif [ -n "${1:-}" ]; then
    usage >&2
    die "unknown up argument: $1"
  fi
  stack_require_docker
  stack_check_local_docker
  refuse_existing_project_resources
  step "Validating Compose configuration"
  stack_config_quiet

  if [ "$skip_build" = "false" ]; then
    build_images
  else
    step "Skipping app/daemon image builds (--skip-build)"
  fi

  if ! docker image inspect kk-studio-minio-client:RELEASE.2025-04-16T18-13-26Z >/dev/null 2>&1; then
    compose build minio-init
  fi
  stack_create_tls
  trap 'cleanup_failed_up $?' EXIT
  step "Starting apps and daemon ingress"
  compose up --detach --no-build app-a app-b daemon-ingress
  wait_http "$APP_A_URL/actuator/health" "app-a health"
  wait_http "$APP_B_URL/actuator/health" "app-b health"

  step "Initializing private daemon workspaces"
  compose up --no-build workspace-init
  local https_a="https://127.0.0.1:${DISTRIBUTED_HTTPS_A_PORT:-18482}"
  local https_b="https://127.0.0.1:${DISTRIBUTED_HTTPS_B_PORT:-18483}"
  stack_bind_environment "$https_a" daemon-a https://daemon-ingress:8441 "$DISTRIBUTED_ENV_A_NAME"
  stack_bind_environment "$https_b" daemon-b https://daemon-ingress:8442 "$DISTRIBUTED_ENV_B_NAME"
  stack_bind_environment "$https_a" daemon-c https://daemon-ingress:8443 "$DISTRIBUTED_ENV_C_NAME"

  step "Starting daemons"
  compose up --detach --no-build daemon-a daemon-b daemon-c
  wait_environment_ready "$APP_A_URL" "$DISTRIBUTED_ENV_A_NAME" a
  wait_environment_ready "$APP_B_URL" "$DISTRIBUTED_ENV_B_NAME" b
  wait_environment_ready "$APP_A_URL" "$DISTRIBUTED_ENV_C_NAME" c
  trap - EXIT
  step "Distributed stack is up"
  step "app-a: $APP_A_URL  app-b: $APP_B_URL"
}

cmd_status() {
  stack_require_docker
  "${COMPOSE[@]}" ps --format 'table {{.Service}}\t{{.State}}\t{{.Status}}' || true
  local label url env_name status cookie
  for label in a b; do
    if [ "$label" = "a" ]; then
      url=$APP_A_URL
      env_name=$DISTRIBUTED_ENV_A_NAME
    else
      url=$APP_B_URL
      env_name=$DISTRIBUTED_ENV_B_NAME
    fi
    if curl -fsS "$url/actuator/health" >/dev/null 2>&1; then
      cookie=$(e2e_studio_login "$url")
      status=$(environment_status "$url" "$env_name" "$cookie")
      printf '%s health=UP environment=%s=%s\n' "$url" "$env_name" "$status"
    else
      printf '%s health=DOWN\n' "$url"
    fi
  done
}

cmd_logs() {
  stack_require_docker
  local tail=${DISTRIBUTED_LOG_TAIL:-200}
  if [ "$#" -gt 0 ]; then
    "${COMPOSE[@]}" logs --tail "$tail" "$@"
  else
    "${COMPOSE[@]}" logs --tail "$tail" "${SERVICES[@]}"
  fi
}

# 幂等 DB 故障注入：只把 app-a 容器从 node-a-db 网络断开/接回。
# daemon-a 网络和 daemon workspace 不被触碰；app-a 继续通过 app-ingress-a 暴露。
app_a_container() {
  compose ps -q app-a
}

node_a_db_network() {
  docker network ls -q \
    --filter "label=com.docker.compose.project=$PROJECT_NAME" \
    --filter 'label=com.docker.compose.network=node-a-db' | head -n 1
}

app_a_db_disconnect_state() {
  local container network network_name
  container=$(app_a_container)
  network=$(node_a_db_network)
  [ -n "$container" ] && [ -n "$network" ] || return 0
  network_name=$(docker network inspect -f '{{.Name}}' "$network")
  docker inspect -f '{{range $net, $conf := .NetworkSettings.Networks}}{{$net}} {{end}}' \
    "$container" 2>/dev/null | tr ' ' '\n' | grep -Fx "$network_name" || true
}

cmd_disconnect_db_a() {
  stack_require_docker
  local container network
  container=$(app_a_container)
  network=$(node_a_db_network)
  [ -n "$container" ] && [ -n "$network" ] || die 'distributed app-a container or node-a-db network is not running'
  if [ -n "$(app_a_db_disconnect_state)" ]; then
    step "Disconnecting app-a from node-a-db"
    docker network disconnect "$network" "$container"
  else
    step "app-a is already disconnected from node-a-db"
  fi
}

cmd_reconnect_db_a() {
  stack_require_docker
  local container network
  container=$(app_a_container)
  network=$(node_a_db_network)
  [ -n "$container" ] && [ -n "$network" ] || die 'distributed app-a container or node-a-db network is not running'
  if [ -z "$(app_a_db_disconnect_state)" ]; then
    step "Reconnecting app-a to node-a-db"
    docker network connect "$network" "$container"
  else
    step "app-a is already connected to node-a-db"
  fi
}

cmd_stop_app_a() {
  stack_require_docker
  step "Stopping app-a"
  "${COMPOSE[@]}" stop app-a
}

cmd_stop_app_b() {
  stack_require_docker
  step "Stopping app-b"
  "${COMPOSE[@]}" stop app-b
}

cmd_start_app_a() {
  stack_require_docker
  step "Starting app-a"
  "${COMPOSE[@]}" start app-a
  wait_http "$APP_A_URL/actuator/health" "app-a health"
}

cmd_start_app_b() {
  stack_require_docker
  step "Starting app-b"
  "${COMPOSE[@]}" start app-b
  wait_http "$APP_B_URL/actuator/health" "app-b health"
}

cmd_kill_app_a() {
  stack_require_docker
  step "Killing app-a"
  "${COMPOSE[@]}" kill app-a
}

cmd_kill_app_b() {
  stack_require_docker
  step "Killing app-b"
  "${COMPOSE[@]}" kill app-b
}

cmd_crash_restart_daemon_c() {
  stack_require_docker
  step "Force-restarting daemon-c with an empty runtime journal"
  compose kill -s SIGKILL daemon-c
  compose start daemon-c
}

cmd_down() {
  stack_require_docker
  local remove_volumes=false
  if [ "${1:-}" = "--volumes" ]; then
    remove_volumes=true
  elif [ -n "${1:-}" ]; then
    usage >&2
    die "unknown down argument: $1"
  fi
  step "Removing distributed stack"
  stack_down "$remove_volumes"
  if [ "$remove_volumes" = true ]; then
    stack_delete_tls
  fi
}

cmd_verify() {
  stack_require_docker
  step "Validating Compose configuration"
  stack_config_quiet
  step "Validating network invariants"
  node "$SCRIPT_DIR/validate-distributed.mjs" --compose-file "$COMPOSE_FILE"
  step "Compose config and topology invariants verified"
}

case "${1:-help}" in
  up)
    shift
    cmd_up "$@"
    ;;
  status)
    cmd_status
    ;;
  tls-ca)
    stack_tls_path
    printf '%s/ca.crt\n' "$STACK_TLS_DIR"
    ;;
  logs)
    shift
    cmd_logs "$@"
    ;;
  disconnect-db-a)
    cmd_disconnect_db_a
    ;;
  reconnect-db-a)
    cmd_reconnect_db_a
    ;;
  stop-app-a)
    cmd_stop_app_a
    ;;
  stop-app-b)
    cmd_stop_app_b
    ;;
  start-app-a)
    cmd_start_app_a
    ;;
  start-app-b)
    cmd_start_app_b
    ;;
  kill-app-a)
    cmd_kill_app_a
    ;;
  kill-app-b)
    cmd_kill_app_b
    ;;
  crash-restart-daemon-c)
    cmd_crash_restart_daemon_c
    ;;
  replace-daemon-b)
    stack_tls_path
    compose stop daemon-b daemon-c
    stack_bind_environment "https://127.0.0.1:${DISTRIBUTED_HTTPS_B_PORT:-18483}" daemon-c https://daemon-ingress:8443 "$DISTRIBUTED_ENV_B_NAME"
    compose run -d --no-deps --name "$PROJECT_NAME-daemon-c-takeover" \
      -e "KK_STUDIO_DAEMON_ENVIRONMENT_NAME=$DISTRIBUTED_ENV_B_NAME" daemon-c
    ;;
  restore-daemon-b)
    stack_tls_path
    if docker container inspect "$PROJECT_NAME-daemon-c-takeover" >/dev/null 2>&1; then
      docker rm -f "$PROJECT_NAME-daemon-c-takeover"
    fi
    stack_bind_environment "https://127.0.0.1:${DISTRIBUTED_HTTPS_B_PORT:-18483}" daemon-b https://daemon-ingress:8442 "$DISTRIBUTED_ENV_B_NAME"
    compose start daemon-b daemon-c
    wait_environment_ready "$APP_B_URL" "$DISTRIBUTED_ENV_B_NAME" b
    wait_environment_ready "$APP_A_URL" "$DISTRIBUTED_ENV_C_NAME" c
    ;;
  verify)
    cmd_verify
    ;;
  down)
    shift
    cmd_down "$@"
    ;;
  help | -h | --help)
    usage
    ;;
  *)
    usage >&2
    die "unknown command: $1"
    ;;
esac
