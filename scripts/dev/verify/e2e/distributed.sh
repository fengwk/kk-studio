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
# Daemon cards are provisioned by the operator on the host with kk-cli daemon bind and a
# trusted HTTPS Studio origin reachable from both host and each daemon container. Bind each
# Environment under a separate isolated HOME; this runner validates one private UUID card per root.

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$SCRIPT_DIR/../../lib/repo-root.sh"
resolve_repo_root "$SCRIPT_DIR"
source "$SCRIPT_DIR/../../lib/compose-stack.sh"
source "$SCRIPT_DIR/lib/studio-auth.sh"
# Compose 与运行时资产属于 deploy/；本脚本只做宿主生命周期编排。
COMPOSE_FILE="$REPO_ROOT/deploy/distributed/compose.yaml"
COMPOSE=(docker compose -f "$COMPOSE_FILE")

DISTRIBUTED_APP_A_PORT=${DISTRIBUTED_APP_A_PORT:-18082}
DISTRIBUTED_APP_B_PORT=${DISTRIBUTED_APP_B_PORT:-18083}
APP_A_URL="http://127.0.0.1:$DISTRIBUTED_APP_A_PORT"
APP_B_URL="http://127.0.0.1:$DISTRIBUTED_APP_B_PORT"
DISTRIBUTED_ENV_A_NAME=${DISTRIBUTED_ENV_A_NAME:-distributed-a}
DISTRIBUTED_ENV_B_NAME=${DISTRIBUTED_ENV_B_NAME:-distributed-b}
DISTRIBUTED_ENV_C_NAME=${DISTRIBUTED_ENV_C_NAME:-distributed-c}
DISTRIBUTED_ENV_A_ID=${DISTRIBUTED_ENV_A_ID:-33333333-3333-3333-3333-333333333333}
DISTRIBUTED_ENV_B_ID=${DISTRIBUTED_ENV_B_ID:-44444444-4444-4444-4444-444444444444}
DISTRIBUTED_ENV_C_ID=${DISTRIBUTED_ENV_C_ID:-55555555-5555-5555-5555-555555555555}
DISTRIBUTED_CARD_ROOT_A=${DISTRIBUTED_CARD_ROOT_A:-}
DISTRIBUTED_CARD_ROOT_B=${DISTRIBUTED_CARD_ROOT_B:-}
DISTRIBUTED_CARD_ROOT_C=${DISTRIBUTED_CARD_ROOT_C:-}
DISTRIBUTED_DAEMON_UID=$(id -u)
DISTRIBUTED_DAEMON_GID=$(id -g)
export DISTRIBUTED_APP_A_PORT DISTRIBUTED_APP_B_PORT DISTRIBUTED_ENV_A_NAME DISTRIBUTED_ENV_B_NAME DISTRIBUTED_ENV_C_NAME
export DISTRIBUTED_ENV_A_ID DISTRIBUTED_ENV_B_ID DISTRIBUTED_ENV_C_ID
export DISTRIBUTED_CARD_ROOT_A DISTRIBUTED_CARD_ROOT_B DISTRIBUTED_CARD_ROOT_C
export DISTRIBUTED_DAEMON_UID DISTRIBUTED_DAEMON_GID

SERVICES=(postgres minio minio-init http-mock app-a app-b workspace-init daemon-a daemon-b daemon-ingress daemon-c)
NODE_A_DB_NETWORK=kk-studio-distributed_node-a-db
APP_A_CONTAINER=kk-studio-distributed-app-a-1

usage() {
  cat <<'EOF'
Usage: scripts/dev/verify/e2e/distributed.sh <command> [arguments]

Commands:
  up [--skip-build]      Build images, start the stack and wait for both daemon READY projections.
                         Requires three distinct operator-provisioned native card roots A/B/C,
                         each containing only its seeded UUID card. Bind each under a separate HOME.
                         --skip-build skips only app/daemon images; shared MinIO client is still built.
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
  restart-daemon-c       Restart daemon-c container.
  verify                 Validate Compose config and network invariants without
                         starting any container.
  down [--volumes]       Remove containers and networks; add --volumes to drop
                         the PostgreSQL/MinIO/daemon workspace volumes.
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

validate_card_roots() {
  local -a roots=("$DISTRIBUTED_CARD_ROOT_A" "$DISTRIBUTED_CARD_ROOT_B" "$DISTRIBUTED_CARD_ROOT_C")
  local -a ids=("$DISTRIBUTED_ENV_A_ID" "$DISTRIBUTED_ENV_B_ID" "$DISTRIBUTED_ENV_C_ID")
  local -a names=("$DISTRIBUTED_ENV_A_NAME" "$DISTRIBUTED_ENV_B_NAME" "$DISTRIBUTED_ENV_C_NAME")
  local -a suffixes=(A B C)
  local index other
  for index in 0 1 2; do
    case "${roots[$index]}" in
      /*) ;;
      *) die "DISTRIBUTED_CARD_ROOT_${suffixes[$index]} must be an absolute host card-root path" ;;
    esac
    for other in 0 1 2; do
      if [ "$index" -lt "$other" ] && [ "${roots[$index]}" = "${roots[$other]}" ]; then
        die "distributed daemons require three distinct card-root directories"
      fi
      if [ "$index" -lt "$other" ] && [ "${ids[$index]}" = "${ids[$other]}" ]; then
        die "distributed daemons require three distinct Environment UUIDs"
      fi
    done
    node "$REPO_ROOT/scripts/dev/verify/reliability/validate-card.mjs" "${roots[$index]}" "${ids[$index]}" "${names[$index]}"
  done
}

build_images() {
  step "Building app image"
  docker build \
    --file "$REPO_ROOT/deploy/local/Dockerfile" \
    --tag "${DISTRIBUTED_APP_IMAGE:-kk-studio-app:distributed}" \
    --build-arg "KK_STUDIO_BUILD_HTTP_PROXY=${KK_STUDIO_BUILD_HTTP_PROXY:-}" \
    --build-arg "KK_STUDIO_BUILD_HTTPS_PROXY=${KK_STUDIO_BUILD_HTTPS_PROXY:-}" \
    --build-arg "KK_STUDIO_BUILD_NO_PROXY=${KK_STUDIO_BUILD_NO_PROXY:-}" \
    --build-arg "KK_STUDIO_MAVEN_BUILD_OPTS=${KK_STUDIO_MAVEN_BUILD_OPTS:-}" \
    "$REPO_ROOT"
  step "Building daemon image"
  docker build \
    --file "$REPO_ROOT/deploy/reliability/daemon.Dockerfile" \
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
  step "Validating operator-provisioned native daemon cards"
  validate_card_roots
  step "Validating Compose configuration"
  stack_config_quiet

  if [ "$skip_build" = "false" ]; then
    build_images
  else
    step "Skipping app/daemon image builds (--skip-build)"
  fi

  step "Building shared MinIO client image"
  "${COMPOSE[@]}" build minio-init

  step "Starting distributed stack"
  stack_up_wait
  wait_http "$APP_A_URL/actuator/health" "app-a health"
  wait_http "$APP_B_URL/actuator/health" "app-b health"
  wait_environment_ready "$APP_A_URL" "$DISTRIBUTED_ENV_A_NAME" a
  wait_environment_ready "$APP_B_URL" "$DISTRIBUTED_ENV_B_NAME" b
  wait_environment_ready "$APP_A_URL" "$DISTRIBUTED_ENV_C_NAME" c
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
app_a_db_disconnect_state() {
  docker inspect -f '{{range $net, $conf := .NetworkSettings.Networks}}{{$net}} {{end}}' \
    "$APP_A_CONTAINER" 2>/dev/null | tr ' ' '\n' | grep -Fx "$NODE_A_DB_NETWORK" || true
}

cmd_disconnect_db_a() {
  stack_require_docker
  if [ -n "$(app_a_db_disconnect_state)" ]; then
    step "Disconnecting $APP_A_CONTAINER from $NODE_A_DB_NETWORK"
    docker network disconnect "$NODE_A_DB_NETWORK" "$APP_A_CONTAINER"
  else
    step "$APP_A_CONTAINER is already disconnected from $NODE_A_DB_NETWORK"
  fi
}

cmd_reconnect_db_a() {
  stack_require_docker
  if [ -z "$(app_a_db_disconnect_state)" ]; then
    step "Reconnecting $APP_A_CONTAINER to $NODE_A_DB_NETWORK"
    docker network connect "$NODE_A_DB_NETWORK" "$APP_A_CONTAINER"
  else
    step "$APP_A_CONTAINER is already connected to $NODE_A_DB_NETWORK"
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

cmd_restart_daemon_c() {
  stack_require_docker
  step "Restarting daemon-c"
  "${COMPOSE[@]}" restart daemon-c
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
}

cmd_verify() {
  stack_require_docker
  step "Validating operator-provisioned native daemon cards"
  validate_card_roots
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
  restart-daemon-c)
    cmd_restart_daemon_c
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
