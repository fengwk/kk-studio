#!/usr/bin/env bash
# 统一构建包含 Client Web 静态产物与受管 IDE 静态资源的 Server 发行 Fat JAR。
#
# 用法：
#   scripts/dev/package-distribution.sh [--all-modules] [--clean] [extra mvn args...]
#
# 环境变量覆盖：
#   FRONTEND_DIST_DIR  已有前端构建产物目录（须含 index.html）；未提供时在 client/web 执行构建
#   IDE_STATIC_DIR     已有或需复用的 ide-static 目录；未提供时按 manifest+script SHA-256 缓存于 runtime/cache/ide-static/
#   IDE_ARCHIVE_DIR    可选本地 code-server 归档目录（离线环境透传给 stage-ide-static.mjs）
set -euo pipefail

die() { echo "ERROR: $*" >&2; exit 1; }

SCRIPT_HOME=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$SCRIPT_HOME/lib/repo-root.sh"
resolve_repo_root "$SCRIPT_HOME"
source "$SCRIPT_HOME/lib/toolchain.sh"

ALL_MODULES=false
CLEAN_BUILD=false
EXTRA_MVN_ARGS=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --all-modules)
      ALL_MODULES=true
      ;;
    --clean)
      CLEAN_BUILD=true
      ;;
    -h|--help)
      sed -n '2,10p' "$0"
      exit 0
      ;;
    *)
      EXTRA_MVN_ARGS+=("$1")
      ;;
  esac
  shift
done

JAVA_HOME_RESOLVED=$(resolve_build_jdk)

# 1) 暂存或复用受管 IDE 核心静态资源（不改 code-server 清单时直接命中缓存，零重复下载）
MANIFEST_FILE="$REPO_ROOT/environment/runtime-manifest.json"
STAGE_SCRIPT="$REPO_ROOT/scripts/dev/lib/stage-ide-static.mjs"
IDE_CACHE_KEY=$(node -e '
  const crypto = require("node:crypto");
  const fs = require("node:fs");
  const hash = crypto.createHash("sha256");
  hash.update(fs.readFileSync(process.argv[1]));
  hash.update("\0");
  hash.update(fs.readFileSync(process.argv[2]));
  process.stdout.write(hash.digest("hex").slice(0, 16));
' "$MANIFEST_FILE" "$STAGE_SCRIPT")

if [ -z "${IDE_STATIC_DIR:-}" ]; then
  IDE_STATIC_DIR="$REPO_ROOT/runtime/cache/ide-static/$IDE_CACHE_KEY"
fi
IDE_STAMP="$IDE_STATIC_DIR/.staged-key"

if [ -d "$IDE_STATIC_DIR" ] && [ -f "$IDE_STAMP" ] && [ "$(cat "$IDE_STAMP")" = "$IDE_CACHE_KEY" ]; then
  echo "==> Reusing cached ide-static ($IDE_CACHE_KEY) at $IDE_STATIC_DIR"
else
  echo "==> Staging managed ide-static into $IDE_STATIC_DIR"
  mkdir -p "$(dirname "$IDE_STATIC_DIR")"
  if [ -n "${IDE_ARCHIVE_DIR:-}" ]; then
    NODE_USE_ENV_PROXY=1 node "$STAGE_SCRIPT" "$IDE_STATIC_DIR" "$IDE_ARCHIVE_DIR"
  else
    NODE_USE_ENV_PROXY=1 node "$STAGE_SCRIPT" "$IDE_STATIC_DIR"
  fi
  printf '%s\n' "$IDE_CACHE_KEY" > "$IDE_STAMP"
fi

# 2) 构建或复用 Client Web 前端静态产物
if [ -n "${FRONTEND_DIST_DIR:-}" ] && [ ! -f "$FRONTEND_DIST_DIR/index.html" ]; then
  die "FRONTEND_DIST_DIR does not contain index.html: $FRONTEND_DIST_DIR"
fi

# --clean 会删除 Maven target；在其之外暂存本次打包的输入（包括调用方提供的 target 产物）。
FRONTEND_STAGE=
if [ "$CLEAN_BUILD" = "true" ]; then
  mkdir -p "$REPO_ROOT/runtime/cache"
  FRONTEND_STAGE=$(mktemp -d "$REPO_ROOT/runtime/cache/frontend-dist.XXXXXXXX")
  trap 'rm -rf -- "$FRONTEND_STAGE"' EXIT
fi

if [ -z "${FRONTEND_DIST_DIR:-}" ]; then
  FRONTEND_DIST_DIR=${FRONTEND_STAGE:-"$REPO_ROOT/server/web/target/frontend-dist"}
  echo "==> Installing client/web dependencies"
  npm --prefix "$REPO_ROOT/client/web" ci
  echo "==> Building client/web into $FRONTEND_DIST_DIR"
  npm --prefix "$REPO_ROOT/client/web" run build -- --outDir "$FRONTEND_DIST_DIR" --emptyOutDir
elif [ "$CLEAN_BUILD" = "true" ]; then
  cp -R -- "$FRONTEND_DIST_DIR/." "$FRONTEND_STAGE"
  FRONTEND_DIST_DIR=$FRONTEND_STAGE
fi

# 3) 打包 Server 发行 Fat JAR
MVN_CMD=(mvn -f "$REPO_ROOT/server/pom.xml" -B -ntp -Pdistribution -DskipTests)
if [ "$ALL_MODULES" != "true" ]; then
  MVN_CMD+=(-pl web -am)
fi
MVN_CMD+=(
  "-Dkk-studio.frontend.dist=$FRONTEND_DIST_DIR"
  "-Dkk-studio.ide.static=$IDE_STATIC_DIR"
)
if [ "$CLEAN_BUILD" = "true" ]; then
  MVN_CMD+=(clean)
fi
MVN_CMD+=(package)
if [ "${#EXTRA_MVN_ARGS[@]}" -gt 0 ]; then
  MVN_CMD+=("${EXTRA_MVN_ARGS[@]}")
fi

echo "==> Packaging distribution Fat JAR: ${MVN_CMD[*]}"
env JAVA_HOME="$JAVA_HOME_RESOLVED" "${MVN_CMD[@]}"
