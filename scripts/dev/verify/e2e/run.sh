#!/usr/bin/env bash
# scripts/dev/verify/e2e/run.sh — kk-studio 矩阵化 E2E 入口
#
# 快速开始：
#   scripts/dev/verify/e2e/run.sh                  # 启动并清理隔离栈，跑 L1（免费）
#   scripts/dev/verify/e2e/run.sh --rebuild        # 强制 Java 21 clean package 并重启 backend/frontend
#   scripts/dev/verify/e2e/run.sh --real           # + 真实四 Provider 轮次（需 8 个 TEST_* 变量）
#   scripts/dev/verify/e2e/run.sh --real --with-branch
#   scripts/dev/verify/e2e/run.sh --real --with-tools --with-storage  # 真实 Tool turn（Resource 外部化需 S3）
#   scripts/dev/verify/e2e/run.sh --distributed    # + 双节点 distributed mock topology（免费）
#   scripts/dev/verify/e2e/run.sh --ui              # + Playwright UI E2E（截图进报告）
#   scripts/dev/verify/e2e/run.sh --list           # 只打印矩阵，不执行
#
# 文档事实源：
#   docs/dev/testing-and-ci.md
#   node scripts/dev/verify/e2e/run-matrix.mjs --docs
#
# 报告（gitignore）：
#   reports/e2e/<runId>/report.md
#   reports/e2e/latest/report.md
#
# 维护约定：
# - Runner 使用 Node（与前端 npm 同栈）；环境启停仍用 bash
# - 前端 UI 易变：默认矩阵断言 HTTP 契约/状态机，不把脆弱 selector 当门槛
# - 改 API 字段/首发顺序/usage 语义时，必须同步更新矩阵 case 与文档
# - 真模型默认关闭，避免 CI/本地无意识扣费
# - --distributed 是正交 capability，只启停 deploy/distributed 栈，不改变默认单实例路径

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=e2e/lib.sh
source "$SCRIPT_DIR/lib.sh"

REBUILD=false
WITH_TOOLS=false
WITH_BRANCH=false
WITH_STORAGE=false
REAL=false
RESULTS_ONLY=false
REAL_MODEL_ARGS=()
WITH_UI=false
DISTRIBUTED=false
LIST_ONLY=false
DOCS_ONLY=false
ONLY_ARGS=()
UI_ONLY_ARGS=()
API_ONLY_COUNT=0
LEVEL_ARGS=()

usage() {
  cat <<'EOF'
Usage: scripts/dev/verify/e2e/run.sh [options]

Options:
  --rebuild         Force clean package backend + restart backend/frontend (and the daemon with --with-tools)
  --real            Enable all real providers unless --real-model is set
  --real-model ID   Enable real cases for one declared model idSuffix (implies --real)
  --results-only    Keep only case results and timings for an isolated real run
  --with-tools      Enable daemon/tool cases (starts and cleans up an owned daemon)
  --with-branch     Enable branch usage cases (implies --real)
  --with-storage  Enable storage-dependent real model and tool cases (default L1 Blob cases run without this flag)
  --distributed     Run the two-node distributed mock topology (free; no real provider)
  --ui              Enable Playwright UI E2E (screenshots in report)
  --only <caseId>   Run one case id (repeatable)
  --level <Lx>      Filter by level L1/L2/L3/L4/L5 (repeatable)
  --list            List matrix cases
  --docs            Print case docs
  -h, --help        Show help

Env:
  BACKEND_PORT=18081
  FRONTEND_PORT=5173
  # Real provider credential pairs are declared once by the synchronizer:
  #   node scripts/dev/verify/e2e/sync-provider-credentials.mjs --list-env
  # Add --real-model ID to list only that provider's pair. All listed names must be non-empty.
  # Free modes never synchronize host credentials.
  JAVA_HOME_21=...
  DISTRIBUTED_REQUIRE_PREBUILT=1  # require both images for clean HEAD; never rebuild
  E2E_MAVEN_OFFLINE=true  # opt into Maven -o; default is online
  E2E_WORK_DIR=...        # default: $REPO_ROOT/runtime/e2e
  E2E_REPORT_ROOT=...     # matrix and UI report directory (default: $REPO_ROOT/reports/e2e)
  DAEMON_ENV_ROOT=...     # optional tool-case work directory; default: $E2E_WORK_DIR/environment
  DAEMON_ENV_NAME=...          # card name for cases and READY wait (default: DEFAULT_DAEMON_ENV_NAME in lib/fixtures.mjs)
  DAEMON_ENVIRONMENT_ID=30     # positive decimal card number, combined with the authenticated deployment UUID
                               # Not derived from DAEMON_ENV_NAME: when run.sh starts a host Daemon, both must point to the same card
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --rebuild) REBUILD=true; shift ;;
    --real) REAL=true; shift ;;
    --results-only) RESULTS_ONLY=true; shift ;;
    --real-model)
      [ $# -ge 2 ] && [[ "$2" != -* && -n "$2" ]] || die "--real-model requires a model idSuffix"
      [ ${#REAL_MODEL_ARGS[@]} -eq 0 ] || die "--real-model may only be specified once"
      REAL_MODEL_ARGS=(--real-model "$2")
      REAL=true
      shift 2
      ;;
    --with-tools) WITH_TOOLS=true; shift ;;
    --with-branch) WITH_BRANCH=true; REAL=true; shift ;;
    --with-storage) WITH_STORAGE=true; shift ;;
    --ui) WITH_UI=true; shift ;;
    --distributed) DISTRIBUTED=true; shift ;;
    --only)
      ONLY_ARGS+=(--only "$2")
      if [[ "$2" == ui.* ]]; then
        UI_ONLY_ARGS+=(--only "$2")
      else
        API_ONLY_COUNT=$((API_ONLY_COUNT + 1))
      fi
      shift 2
      ;;
    --level) LEVEL_ARGS+=(--level "$2"); shift 2 ;;
    --list) LIST_ONLY=true; shift ;;
    --docs) DOCS_ONLY=true; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die "unknown arg: $1" ;;
  esac
done

if [ ${#UI_ONLY_ARGS[@]} -gt 0 ] && [ "$WITH_UI" != "true" ]; then
  die "UI case selection requires --ui"
fi

# Validate explicit selections even for offline inventory commands.
if [ ${#REAL_MODEL_ARGS[@]} -gt 0 ]; then
  load_e2e_credential_names "${REAL_MODEL_ARGS[@]}" || die "invalid --real-model selection"
fi

if [ "$LIST_ONLY" = "true" ]; then
  node "$SCRIPT_DIR/run-matrix.mjs" --list
  exit 0
fi
if [ "$DOCS_ONLY" = "true" ]; then
  node "$SCRIPT_DIR/run-matrix.mjs" --docs
  exit 0
fi

DISTRIBUTED_RUNNER="$SCRIPT_DIR/distributed.sh"

start_distributed() {
  local revision worktree_status image image_revision reason=''
  local -a images=("${DISTRIBUTED_APP_IMAGE:-kk-studio-app:distributed}" "${DISTRIBUTED_DAEMON_IMAGE:-kk-cli:distributed}")
  revision=$(git -C "$REPO_ROOT" rev-parse HEAD)
  worktree_status=$(git -C "$REPO_ROOT" status --porcelain --untracked-files=normal)
  if [ -n "$worktree_status" ]; then
    reason='worktree has uncommitted changes'
  else
    for image in "${images[@]}"; do
      if ! image_revision=$(docker image inspect --format '{{with index .Config "Labels"}}{{index . "org.opencontainers.image.revision"}}{{end}}' "$image" 2>/dev/null); then
        reason="$image could not be inspected"
        break
      elif [ "$image_revision" != "$revision" ]; then
        reason="$image is not labeled for HEAD $revision"
        break
      fi
    done
  fi
  if [ -z "$reason" ]; then
    step "Reusing distributed images: both are labeled for clean HEAD $revision"
    "$DISTRIBUTED_RUNNER" up --skip-build
  elif [ "${DISTRIBUTED_REQUIRE_PREBUILT:-}" = 1 ]; then
    # Distinguish preflight refusal from startup failure without exposing logs to CI.
    printf 'ERROR: distributed image preflight failed: %s\n' "$reason" >&2
    return 3
  else
    step "Building distributed images: $reason"
    "$DISTRIBUTED_RUNNER" up
  fi
}

# --distributed 是正交 capability：默认单实例路径完全不变；只有显式 --distributed
# 才启停隔离的双节点免费 mock 栈，不与真实 Provider、宿主 Daemon、UI 或 storage
# capability 组合。
if [ "$DISTRIBUTED" = "true" ]; then
  for flag in REAL WITH_TOOLS WITH_BRANCH WITH_STORAGE WITH_UI; do
    if [ "${!flag}" = "true" ]; then
      case "$flag" in
        REAL) flag_name=--real ;;
        WITH_TOOLS) flag_name=--with-tools ;;
        WITH_BRANCH) flag_name=--with-branch ;;
        WITH_STORAGE) flag_name=--with-storage ;;
        WITH_UI) flag_name=--ui ;;
      esac
      die "--distributed cannot be combined with ${flag_name} capability"
    fi
  done
  command -v docker >/dev/null 2>&1 || die "docker is required for --distributed"
  [ -x "$DISTRIBUTED_RUNNER" ] || die "missing distributed runner: $DISTRIBUTED_RUNNER"
  step "Ensuring distributed two-node stack"
  start_distributed
  APP_A_PORT=${DISTRIBUTED_APP_A_PORT:-18082}
  APP_B_PORT=${DISTRIBUTED_APP_B_PORT:-18083}
  BACKEND_URL="http://127.0.0.1:$APP_A_PORT"
  # 双节点模式不启动宿主 frontend；置空可让 runner 自动排除 frontend case。
  FRONTEND_URL=""
  cleanup_distributed() {
    local status=$?
    if ! "$DISTRIBUTED_RUNNER" down --volumes >/dev/null; then
      printf 'ERROR: failed to clean the distributed test stack\n' >&2
      if [ "$status" -eq 0 ]; then status=1; fi
    fi
    exit "$status"
  }
  trap cleanup_distributed EXIT
  NODE_EXTRA_CA_CERTS=$("$DISTRIBUTED_RUNNER" tls-ca)
  STACK_TLS_DIR=${NODE_EXTRA_CA_CERTS%/*}
  export NODE_EXTRA_CA_CERTS STACK_TLS_DIR
fi

RESULTS_ARGS=()
if [ "$RESULTS_ONLY" = "true" ]; then
  [ "$REAL" = "true" ] || die "--results-only requires real mode"
  RESULTS_ARGS=(--results-only)
  # Never trace credential expansion or inherited HTTP/Playwright debug output.
  set +x
  unset NODE_DEBUG NODE_DEBUG_NATIVE DEBUG PWDEBUG
fi

# Gate real provider credentials before any process startup or HTTP request
if [ "$REAL" = "true" ]; then
  if [ ${#REAL_MODEL_ARGS[@]} -eq 0 ]; then
    load_e2e_credential_names || die "failed to load provider credential names"
  fi
  missing_vars=()
  for var_name in "${REAL_CREDENTIAL_VARS[@]}"; do
    if [ -z "${!var_name-}" ]; then
      missing_vars+=("$var_name")
    fi
  done
  if [ ${#missing_vars[@]} -gt 0 ]; then
    die "--real requires the target TEST_*_BASE_URL / TEST_*_API_KEY credential pairs to be set non-empty; missing: ${missing_vars[*]}"
  fi
  # Hold the selected credentials as shell variables; only the synchronizer exports them.
  export -n "${REAL_CREDENTIAL_VARS[@]}"
fi

# 1) ensure stack（--distributed 时栈即 deploy/distributed，跳过宿主单实例栈）
if [ "$DISTRIBUTED" != "true" ]; then
  trap cleanup_owned_stack EXIT
  # Real and browser session fixtures need a READY placement without enabling tool cases.
  START_DAEMON="$WITH_TOOLS"
  if [ "$REAL" = "true" ] || [ "$WITH_UI" = "true" ]; then
    START_DAEMON=true
  fi
  if [ "$RESULTS_ONLY" = "true" ]; then
    step "Starting isolated results-only stack"
    ensure_stack "$REBUILD" "$START_DAEMON" >/dev/null 2>&1
  else
    ensure_stack "$REBUILD" "$START_DAEMON"
  fi
fi

# 2) synchronize provider credentials; --real uses seeded providers
if [ "$REAL" = "true" ]; then
  if [ "$RESULTS_ONLY" = "true" ]; then
    step "Synchronizing provider credentials (results only)"
    sync_e2e_provider_credentials "${REAL_MODEL_ARGS[@]}" >/dev/null 2>&1
  else
    sync_e2e_provider_credentials "${REAL_MODEL_ARGS[@]}"
  fi
  unset "${REAL_CREDENTIAL_VARS[@]}"
  probe_providers() {
    e2e_studio_get "$E2E_STUDIO_COOKIE" "$BACKEND_URL/api/platform/providers" \
      | node "$SCRIPT_DIR/lib/json-probe.mjs" providers-ready "${REAL_MODEL_ARGS[@]:1}"
  }
  if [ "$RESULTS_ONLY" = "true" ]; then
    providers_ready=$(probe_providers 2>/dev/null) || {
      status=$?
      echo "ERROR: Provider readiness check failed" >&2
      exit "$status"
    }
    [ "$providers_ready" = "ok" ] || die "Provider readiness check failed"
  else
    providers_ready=$(probe_providers)
    if [ "$providers_ready" != "ok" ]; then
      die "All target providers must be configured for --real ($providers_ready)"
    fi
  fi
fi

# 3) run matrix
MATRIX_ARGS=(
  --base-url "$BACKEND_URL"
  --daemon-env "$DAEMON_ENV_NAME"
)
if [ "$DISTRIBUTED" != "true" ]; then
  MATRIX_ARGS+=(--frontend-url "$FRONTEND_URL")
fi
if [ "$DISTRIBUTED" = "true" ]; then
  MATRIX_ARGS+=(--distributed --base-url-b "http://127.0.0.1:$APP_B_PORT")
fi
if [ "$REAL" = "true" ]; then MATRIX_ARGS+=(--real "${REAL_MODEL_ARGS[@]}"); fi
if [ "$WITH_TOOLS" = "true" ]; then MATRIX_ARGS+=(--with-tools); fi
if [ "$WITH_BRANCH" = "true" ]; then MATRIX_ARGS+=(--with-branch); fi
if [ "$WITH_STORAGE" = "true" ]; then MATRIX_ARGS+=(--with-storage); fi
MATRIX_ARGS+=("${RESULTS_ARGS[@]}" "${ONLY_ARGS[@]}")
MATRIX_ARGS+=("${LEVEL_ARGS[@]}")
if [ ${#UI_ONLY_ARGS[@]} -gt 0 ] && [ "$API_ONLY_COUNT" -eq 0 ]; then
  # 仍由 API runner 建立本次报告，但不能把空的 API 选择误当作未知 API case。
  MATRIX_ARGS+=(--ui-only)
fi

step "Running matrix"
REPORT_ROOT=${E2E_REPORT_ROOT:-"$REPO_ROOT/reports/e2e"}
UI_RUN_FILE=''
if [ "$WITH_UI" = "true" ] && { [ ${#ONLY_ARGS[@]} -eq 0 ] || [ ${#UI_ONLY_ARGS[@]} -gt 0 ]; }; then
  mkdir -p "$REPORT_ROOT"
  UI_RUN_FILE=$(mktemp "$REPORT_ROOT/.ui-run.XXXXXXXX")
fi
MATRIX_RC=0
E2E_UI_RUN_FILE="$UI_RUN_FILE" node "$SCRIPT_DIR/run-matrix.mjs" "${MATRIX_ARGS[@]}" || MATRIX_RC=$?
if [ -n "$UI_RUN_FILE" ]; then
  RUN_DIR=$(cat "$UI_RUN_FILE")
  rm -f "$UI_RUN_FILE"
fi
if [ "$MATRIX_RC" -eq 2 ]; then exit "$MATRIX_RC"; fi

if [ -n "$UI_RUN_FILE" ]; then
  if [ ! -d "$RUN_DIR" ]; then
    die "matrix run dir missing; cannot attach UI artifacts"
  fi
  if [ "$RESULTS_ONLY" = "true" ]; then step "Running UI E2E"; else step "Running UI E2E into $RUN_DIR"; fi
  set +e
  UI_ARGS=(
    --base-url "$FRONTEND_URL"
    --backend-url "$BACKEND_URL"
    --report-dir "$RUN_DIR"
    --daemon-env "$DAEMON_ENV_NAME"
  )
  if [ "$REAL" = "true" ]; then
    UI_ARGS+=(--real "${REAL_MODEL_ARGS[@]}")
  fi
  if [ "$WITH_TOOLS" = "true" ]; then
    UI_ARGS+=(--with-tools)
  fi
  UI_ARGS+=("${RESULTS_ARGS[@]}" "${UI_ONLY_ARGS[@]}")
  node "$SCRIPT_DIR/ui-smoke.mjs" "${UI_ARGS[@]}"
  UI_RC=$?
  set -e
  # 将 UI 结果附加进 report.md
  if [ -f "$RUN_DIR/ui-report.md" ]; then
    {
      echo ""
      echo "---"
      echo ""
      cat "$RUN_DIR/ui-report.md"
    } >> "$RUN_DIR/report.md"
  fi
  node --input-type=module -e '
    import { pathToFileURL } from "node:url"
    const { publishLatest } = await import(pathToFileURL(process.argv[1]))
    try {
      publishLatest(process.argv[2])
    } catch {
      console.error("E2E report publication failed")
      process.exitCode = 2
    }
  ' "$SCRIPT_DIR/run-matrix.mjs" "$RUN_DIR"
else
  UI_RC=0
fi

if [ "$RESULTS_ONLY" != "true" ]; then echo "Read report: $REPORT_ROOT/latest/report.md"; fi
if [ "$MATRIX_RC" -ne 0 ] || [ "$UI_RC" -ne 0 ]; then
  exit 1
fi
