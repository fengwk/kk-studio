#!/usr/bin/env bash
# Official-release-only, per-environment installer for the Environment Daemon.
# One installation is one Studio card: every managed path and OS service is scoped by its
# canonical environment UUID. Bash 3.2 / GNU and BSD utilities. Card semantics are validated by
# the downloaded kk-cli daemon check command.
# Keep the credential out of tracing and out of every child environment.
set +xva
unset BIND_CODE
BIND_CODE=${KK_STUDIO_BIND_CODE:-}
unset KK_STUDIO_BIND_CODE
set -euo pipefail
umask 077

RELEASE_BASE=https://github.com/fengwk/kk-studio/releases
SERVICE_PREFIX=kk-cli
LAUNCHD_PREFIX=fun.fengwk.kkstudio.kk-cli
UNIT_MARKER='# Managed by scripts/daemon/install.sh'
PLIST_MARKER='<!-- Managed by scripts/daemon/install.sh -->'
UUID_PATTERN='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
VERSION_PATTERN='^[0-9A-Za-z._+-]{1,64}$'

ACTION=help
ACTION_LABEL=安装
ENV_ID=
DELETE_CARD_DATA=false
VERSION=
STUDIO=
CARD_BOUND=false
VERSION_JSON=null
SEEN_OPTIONS=
HOST_OS=
INSTALL_ROOT=
ENV_ROOT=
INSTALLED_LIB=
WORK_DIR=
PREVIOUS_LIB=
WORK_STARTED=false
RECOVERY_REQUIRED=false
LAST_OPERATION=
STDOUT_LOG=
STDERR_LOG=
SERVICE_NAME=
SERVICE_PATH=
SERVICE_MARKER=
LAUNCHD_DOMAIN=
LAUNCHD_TARGET=
BOOTSTRAP_DIR=
MGMT_DIR=
STAGED_BINARY=
DOWNLOADED_ARCHIVE=
OPERATION_ID=
PHASE='1/7 检查环境与输入'
PHASE_CODE=input
FAILURE_REASON=
STOP_ATTEMPTED=false
PROGRAM_PUBLISH_ATTEMPTED=false
HELPER_PID=
HELPER_FIFO=
HELPER_FD_OPEN=false
HELPER_READY=false
TEMP_PATHS=()
SUCCESS_OUTPUT=
VERIFY_TIMEOUT_SECONDS=${DAEMON_VERIFY_TIMEOUT_SECONDS:-30}
VERIFY_STABLE_SECONDS=${DAEMON_VERIFY_STABLE_SECONDS:-3}

usage() {
  cat <<'EOF'
Usage: bash install.sh install --env <UUID> --version <version> --studio <origin>
       bash install.sh update --env <UUID> --version <version>
       bash install.sh status --env <UUID>
       bash install.sh uninstall --env <UUID> [--delete-card-data]
       bash install.sh help

Installs, updates, inspects or removes the official Environment Daemon of exactly one Studio
card. The canonical --env UUID scopes the installation directory and the OS service; two cards
of the same user never share a service, a program directory or an operation lock.

install binds the card to --studio before installing the program and service. It reads
KK_STUDIO_BIND_CODE once from the environment and passes it to kk-cli only through standard input.
update validates the existing card with `kk-cli daemon check` without rebinding it.
The release must be named explicitly by --version; no mutable "latest" release is resolved.

Fixed layout (0700 directories, 0600 files):
  ~/.kk-studio/environments/<environment-id>/{daemon.lock,install.lock,
  lib/,ide/,.work/,last-operation.json}

Service logs on Linux: journalctl --user -u kk-cli-<environment-id>.service
Service logs on macOS: daemon.stdout.log and daemon.stderr.log in the environment directory.

Installation operations are serialized by a kernel lock (install.lock) held through a separate
temporary helper copy: no PID guessing, stale lock directory or flock command is used, and the
helper never loads the library that is about to be replaced. A busy card is reported, not waited on.

There is no historical program or operation log directory. Until the new lib/ is published,
.work/previous-lib holds the old program. If publication fails, the installer restores it;
if interrupted or unable to restore it, rerun update for this card to recover it under lock.
After publication there is no automatic rollback; rerun the installer to repair the service.
last-operation.json holds at most one bounded diagnostic record without secrets.

Uninstall stops and removes only this card's service and program; configuration, credentials,
other user data remain by default. Pass --delete-card-data to explicitly remove
this card's data while retaining the operation-lock files and bounded diagnostic record. It does
not delete the Studio card.

Status exits 0 when the service is active/loaded, 1 when it is absent, 3 when it is installed
but inactive/not loaded. Loaded is not a running-process check.
DAEMON_VERIFY_TIMEOUT_SECONDS=30 and DAEMON_VERIFY_STABLE_SECONDS=3 control the startup and
stability windows (non-negative integers; 0 checks immediately).
EOF
}

stage() {
  PHASE=$1
  PHASE_CODE=${2:-$PHASE_CODE}
  echo "[$PHASE]" >&2
}
fail() {
  FAILURE_REASON=$*
  exit 1
}
require_cmd() { command -v "$1" >/dev/null 2>&1 || fail "missing command: $1"; }
absolute_path() {
  case "$1" in /*) ;; *) fail "$2 must be an absolute path" ;; esac
  case "$1" in *[[:cntrl:]]*) fail "$2 must not contain control characters" ;; esac
  case "/${1#/}/" in */../* | */./* | *//*) fail "$2 must not contain dot or empty path segments" ;; esac
}
file_owner_uid() { stat -c '%u' "$1" 2>/dev/null || stat -f '%u' "$1" 2>/dev/null; }
file_mode() { stat -c '%a' "$1" 2>/dev/null || stat -f '%Lp' "$1" 2>/dev/null; }
check_metadata() {
  local path=$1 mask=$2 owner mode
  owner=$(file_owner_uid "$path") || fail "cannot inspect owner: $path"
  [ "$owner" = "$(id -u)" ] || fail "must be owned by the current user: $path"
  mode=$(file_mode "$path") || fail "cannot inspect permissions: $path"
  case "$mode" in '' | *[!0-7]*) fail "cannot interpret permissions: $path" ;; esac
  (( (8#$mode & mask) == 0 )) || fail "unsafe permissions: $path"
}
check_private_directory() {
  local path=$1
  [ ! -L "$path" ] || fail "symbolic link directory is unsafe: $path"
  if [ -e "$path" ]; then
    [ -d "$path" ] || fail "must be a directory: $path"
    check_metadata "$path" 8#077
  fi
}
check_file() {
  local path=$1 private=$2
  [ ! -L "$path" ] || fail "symbolic link file is unsafe: $path"
  [ -f "$path" ] && [ -r "$path" ] || fail "must be a readable regular file: $path"
  if [ "$private" = true ]; then check_metadata "$path" 8#077; else check_metadata "$path" 8#022; fi
  local mode
  mode=$(file_mode "$path")
  (( (8#$mode & 8#400) != 0 )) || fail "must be readable by its owner: $path"
}
ensure_private_root() {
  local path=$1
  if [ ! -e "$path" ]; then mkdir -m 0700 "$path" || fail "无法创建受管目录。"; fi
  check_private_directory "$path"
}
reject_unsupported_baseline() {
  local path
  for path in "$INSTALL_ROOT/daemon.json" "$INSTALL_ROOT/daemon.token"; do
    if [ -e "$path" ] || [ -L "$path" ]; then
      fail "检测到不受支持的旧版全局 Daemon 安装（$path）；未清理或修改旧数据。请先人工确认并迁移后重试。"
    fi
  done
}
check_managed_paths() {
  local path
  check_private_directory "$INSTALL_ROOT"
  check_private_directory "$INSTALL_ROOT/environments"
  check_private_directory "$ENV_ROOT"
  for path in "$INSTALLED_LIB" "$ENV_ROOT/ide" "$WORK_DIR"; do
    check_private_directory "$path"
  done
  for path in "$LAST_OPERATION" "$STDOUT_LOG" "$STDERR_LOG"; do
    if [ -e "$path" ] || [ -L "$path" ]; then check_file "$path" true; fi
  done
}

validate_environment_id_value() {
  [[ $1 =~ $UUID_PATTERN ]] ||
    fail "--env must be a canonical lowercase UUID (value not echoed)"
  ENV_ID=$1
}
validate_version() { [[ $VERSION =~ $VERSION_PATTERN ]] || fail "invalid version"; }
new_operation_id() {
  local hex nibble variant
  hex=$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')
  nibble=$((16#${hex:16:1}))
  case $((nibble % 4)) in 0) variant=8 ;; 1) variant=9 ;; 2) variant=a ;; 3) variant=b ;; esac
  printf '%s-%s-4%s-%s%s-%s\n' "${hex:0:8}" "${hex:8:4}" "${hex:13:3}" "$variant" "${hex:17:3}" "${hex:20:12}"
}

# Written only while this operation holds install.lock. Fixed fields only: no free-form message,
# no configuration or token, no caller-supplied text. The record is atomically replaced and any
# real I/O failure is reported to the caller; there is no silent success and no retry/backup.
write_last_operation() {
  local result=$1 code=$2 timestamp json temporary
  if [ ! -d "$ENV_ROOT" ]; then
    echo "无法写入本机诊断记录：受管目录不存在。" >&2
    return 1
  fi
  timestamp=$(( $(date +%s) * 1000 ))
  json=$(printf '{"operationId":"%s","type":"%s","targetVersion":%s,"phase":"%s","result":"%s","time":%s,"errorCode":%s}' \
    "$OPERATION_ID" "$ACTION" "$VERSION_JSON" "$PHASE_CODE" "$result" "$timestamp" "$code")
  if (( ${#json} > 4096 )); then
    echo "无法写入本机诊断记录：记录超出上限。" >&2
    return 1
  fi
  temporary="$ENV_ROOT/.last-operation.json.tmp.$$"
  if ! printf '%s\n' "$json" >"$temporary"; then
    echo "无法写入本机诊断记录：$LAST_OPERATION" >&2
    rm -f "$temporary"
    return 1
  fi
  if ! chmod 0600 "$temporary"; then
    echo "无法写入本机诊断记录：$LAST_OPERATION" >&2
    rm -f "$temporary"
    return 1
  fi
  if ! mv -f "$temporary" "$LAST_OPERATION"; then
    echo "无法写入本机诊断记录：$LAST_OPERATION" >&2
    rm -f "$temporary"
    return 1
  fi
  return 0
}
needs_program_restore() {
  [ ! -e "$INSTALLED_LIB" ] && [ ! -L "$INSTALLED_LIB" ] &&
    { [ -e "$PREVIOUS_LIB" ] || [ -L "$PREVIOUS_LIB" ]; }
}
# Only called under install.lock after ownership and managed path checks. The caller checks
# that lib/ is absent, so mv cannot nest previous-lib inside an existing directory.
restore_program() {
  RECOVERY_REQUIRED=true
  if mv "$PREVIOUS_LIB" "$INSTALLED_LIB"; then
    RECOVERY_REQUIRED=false
    return 0
  fi
  return 1
}
# 受管暂存的删除失败必须被看见：成功结果只能在清理成功后写入。
cleanup() {
  local code=$? failure=$FAILURE_REASON path cleanup_failed=false operation_result= operation_error=null published=false
  trap - EXIT
  trap '' INT TERM
  # A signal can arrive after rename but before the shell moves to the next command.
  if [ "$PROGRAM_PUBLISH_ATTEMPTED" = true ] && [ ! -e "$WORK_DIR/lib" ] && [ -d "$INSTALLED_LIB" ]; then
    published=true
  fi
  # A recorded failure must never be reported as success if an error path lost its status.
  if [ "$code" -eq 0 ] && [ -n "$FAILURE_REASON" ]; then code=1; fi
  for path in ${TEMP_PATHS[@]+"${TEMP_PATHS[@]}"}; do
    if ! rm -f "$path"; then cleanup_failed=true; fi
  done
  if [ "$WORK_STARTED" = true ]; then
    if needs_program_restore && ! restore_program; then
      if [ "$code" -eq 0 ]; then code=1; fi
      PHASE_CODE=restore
      failure="${failure:+$failure }无法恢复旧程序目录。"
    fi
    if [ "$RECOVERY_REQUIRED" = false ]; then
      if ! rm -rf "$WORK_DIR"; then cleanup_failed=true; fi
    fi
  fi
  if [ "$HELPER_READY" = true ]; then
    if [ "$code" -eq 0 ] && [ "$cleanup_failed" = true ]; then
      code=1
      PHASE='清理受管暂存'
      PHASE_CODE=cleanup
      failure='受管暂存未能完全清理。'
    fi
    if [ "$code" -ne 0 ]; then
      operation_result=failed
      operation_error=$(printf '"%s"' "$PHASE_CODE")
    else
      operation_result=succeeded
    fi
    # 固定结果必须与清理结果一致：清理失败或记录写不进去都不能宣称成功。
    if ! write_last_operation "$operation_result" "$operation_error"; then
      code=1
    fi
  fi
  if ! release_install_lock; then
    echo "安装操作锁未能正常释放；锁由进程退出释放。" >&2
    code=1
  fi
  if [ -n "$MGMT_DIR" ]; then
    if ! rm -rf "$MGMT_DIR"; then
      echo "无法清理独立管理副本：$MGMT_DIR" >&2
      code=1
    fi
    MGMT_DIR=
  fi
  if [ -n "$BOOTSTRAP_DIR" ]; then
    if ! rm -rf "$BOOTSTRAP_DIR"; then
      echo "无法清理系统临时目录：$BOOTSTRAP_DIR" >&2
      code=1
    fi
    BOOTSTRAP_DIR=
  fi
  if [ "$code" -eq 0 ] && [ -n "$SUCCESS_OUTPUT" ]; then
    printf '%s\n' "$SUCCESS_OUTPUT"
  fi
  if [ "$code" -ne 0 ] && [ "$ACTION" != status ] && [ "$ACTION" != help ]; then
    echo "${ACTION_LABEL}失败 [${PHASE}]：${failure:-该阶段操作未完成。}" >&2
    if [ "$RECOVERY_REQUIRED" = true ] && needs_program_restore; then
      echo "当前程序目录缺失，未清理恢复目录：$PREVIOUS_LIB" >&2
      printf '下一步：修正恢复目录或其父目录的问题后，重新执行 bash install.sh update --env %s --version <version>；不要删除 .work。\n' "$ENV_ID" >&2
    elif [ "$published" = true ]; then
      echo "新程序已发布；未自动回滚，请检查服务状态。" >&2
    elif [ "$STOP_ATTEMPTED" = true ]; then
      echo "受管程序尚未替换；已尝试停止服务，请检查服务状态。" >&2
    elif [ "$CARD_BOUND" = true ]; then
      echo "卡片已绑定，受管程序尚未替换。" >&2
    else
      echo "现有程序、配置和服务未改动。" >&2
    fi
    if [ -d "$ENV_ROOT" ] && [ -f "$LAST_OPERATION" ]; then
      echo "本机诊断：$LAST_OPERATION" >&2
    fi
    if [ "$HOST_OS" = Darwin ] && [ "$published" = true ]; then
      echo "下一步：查看日志 ${STDERR_LOG}，修正后重新执行对应命令。" >&2
    elif [ "$HOST_OS" = Linux ]; then
      echo "下一步：运行 systemctl --user status $SERVICE_NAME 检查服务状态。" >&2
    fi
    echo "下一步：修正上述问题后重新执行对应命令。" >&2
  fi
  exit "$code"
}
trap cleanup EXIT
trap 'FAILURE_REASON="操作被中断。"; exit 130' INT
trap 'FAILURE_REASON="操作被中断。"; exit 143' TERM

ownership_conflict() {
  local reason=$1 actual_path=${2:-$SERVICE_PATH}
  # Explicit ${reason} boundary: Bash 3 in a UTF-8 locale otherwise consumes the first byte of
  # the following non-ASCII punctuation as part of the variable name under `set -u`.
  FAILURE_REASON="拒绝操作非受管服务（${reason}）"
  echo "安装失败：拒绝操作非受管服务（${reason}）。未自动回滚，未知文件未变更。" >&2
  echo "服务定义：$actual_path" >&2
  if [ "$HOST_OS" = Linux ]; then
    echo "下一步：运行 systemctl --user status $SERVICE_NAME 确认归属后再处理。不要伪造所有权标记，不要改动未知文件。" >&2
  else
    echo "下一步：运行 launchctl print $LAUNCHD_TARGET 确认归属后再处理。不要伪造所有权标记，不要改动未知文件。" >&2
  fi
  PHASE_CODE=ownership
  exit 1
}
# Ownership requires the current user, the exact marker and the UUID-scoped program/config paths;
# a definition that merely shares the expected name is not claimable.
require_ownership() {
  local fragment= marker owner mode
  if [ "$HOST_OS" = Linux ]; then
    fragment=$(systemctl --user show --property=FragmentPath --value "$SERVICE_NAME") ||
      fail "cannot inspect systemd service ownership"
    if [ -n "$fragment" ] && [ "$fragment" != "$SERVICE_PATH" ] &&
      [ ! "$fragment" -ef "$SERVICE_PATH" ]; then
      ownership_conflict "service resolves to another definition" "$fragment"
    fi
  fi
  if [ -e "$SERVICE_PATH" ] || [ -L "$SERVICE_PATH" ]; then
    [ ! -L "$SERVICE_PATH" ] && [ -f "$SERVICE_PATH" ] ||
      ownership_conflict "definition is a symlink or not a regular file"
    if [ "$HOST_OS" = Linux ]; then marker=$(head -n 1 "$SERVICE_PATH");
    else marker=$(sed -n '2p' "$SERVICE_PATH"); fi
    [ "$marker" = "$SERVICE_MARKER" ] || ownership_conflict "missing ownership marker"
    owner=$(file_owner_uid "$SERVICE_PATH") || ownership_conflict "cannot inspect definition owner"
    [ "$owner" = "$(id -u)" ] || ownership_conflict "definition belongs to another user"
    mode=$(file_mode "$SERVICE_PATH") || ownership_conflict "cannot inspect definition permissions"
    case "$mode" in '' | *[!0-7]*) ownership_conflict "cannot interpret definition permissions" ;; esac
    (( (8#$mode & 8#022) == 0 )) || ownership_conflict "definition is group/other writable"
    check_file "$SERVICE_PATH" false
    grep -Fq -- "$INSTALLED_LIB/kk-cli" "$SERVICE_PATH" ||
      ownership_conflict "definition does not run this environment program"
  elif [ "$HOST_OS" = Darwin ] && launchd_loaded; then
    ownership_conflict "job is loaded but its definition is absent"
  elif [ "$HOST_OS" = Linux ] && [ -n "$fragment" ]; then
    ownership_conflict "resolved definition is absent from disk" "$fragment"
  fi
}
require_manager() {
  if [ "$HOST_OS" = Linux ]; then
    require_cmd systemctl
    systemctl --user --no-pager show-environment >/dev/null 2>&1 ||
      fail "systemctl --user is unavailable or unusable"
  else
    require_cmd launchctl
    launchctl print "$LAUNCHD_DOMAIN" >/dev/null 2>&1 ||
      fail "launchctl GUI domain $LAUNCHD_DOMAIN is unavailable"
  fi
}
launchd_loaded() { launchctl print "$LAUNCHD_TARGET" >/dev/null 2>&1; }

# 本机发行平台：uname 结果映射到官方归档的 os/arch 命名。不支持的平台 fail closed。
resolve_release_platform() {
  local machine
  case "$HOST_OS" in
    Linux) RELEASE_OS=linux; KO_OS=linux ;;
    Darwin) RELEASE_OS=macos; KO_OS=darwin ;;
    *) fail "unsupported operating system: $HOST_OS" ;;
  esac
  machine=$(uname -m)
  case "$machine" in
    x86_64 | amd64) RELEASE_ARCH=amd64; KO_ARCH=x64 ;;
    arm64 | aarch64) RELEASE_ARCH=arm64; KO_ARCH=arm64 ;;
    *) fail "unsupported architecture: $machine" ;;
  esac
}
release_curl() {
  local progress=--silent
  if [ "${1:-}" = --archive ]; then
    shift
    if [ -t 2 ]; then progress=--progress-bar; fi
  fi
  curl -q --fail "$progress" --show-error --location --proto '=https' --proto-redir '=https' "$@"
}
# 下载/解包在系统临时目录进行，绝不进入卡片目录：取得安装操作锁之前，另一个操作不得清理这里的文件。
bootstrap_directory() {
  local base=${TMPDIR:-/tmp}
  [ -d "$base" ] || fail "系统临时目录不存在。"
  BOOTSTRAP_DIR=$(mktemp -d "$base/kk-studio-install.XXXXXXXX") ||
    fail "无法创建系统临时目录。"
  chmod 0700 "$BOOTSTRAP_DIR"
}
download_daemon() {
  local asset checksum expected actual pattern
  require_cmd curl
  RELEASE_TAG="v$VERSION"
  [[ $RELEASE_TAG =~ ^v[0-9A-Za-z._+-]{1,64}$ ]] || fail "invalid official release tag"
  echo "版本：${RELEASE_TAG}；平台：${RELEASE_OS}-${RELEASE_ARCH}" >&2
  stage '3/7 下载归档' download
  bootstrap_directory
  asset="kk-cli-$RELEASE_TAG-$RELEASE_OS-$RELEASE_ARCH.tar.gz"
  DOWNLOADED_ARCHIVE="$BOOTSTRAP_DIR/$asset"
  checksum="$DOWNLOADED_ARCHIVE.sha256"
  release_curl --archive --output "$DOWNLOADED_ARCHIVE" "$RELEASE_BASE/download/$RELEASE_TAG/$asset" ||
    fail "无法下载：正式版本发行归档获取失败。请检查网络后重试。"
  release_curl --output "$checksum" "$RELEASE_BASE/download/$RELEASE_TAG/$asset.sha256" ||
    fail "无法下载：正式版本 SHA256 获取失败。请检查网络后重试。"
  stage '4/7 校验解包配置' verify
  expected=$(cat "$checksum")
  pattern=${asset//./\\.}
  pattern=${pattern//+/\\+}
  pattern="^([0-9a-fA-F]{64})[[:blank:]]+\\*?${pattern}$"
  [[ $expected =~ $pattern ]] || fail "校验失败：SHA256 文件格式无效。"
  expected=${BASH_REMATCH[1]}
  if command -v sha256sum >/dev/null 2>&1; then actual=$(sha256sum "$DOWNLOADED_ARCHIVE");
  else require_cmd shasum; actual=$(shasum -a 256 "$DOWNLOADED_ARCHIVE"); fi
  expected=$(printf '%s' "$expected" | tr 'A-F' 'a-f')
  [ "${actual%% *}" = "$expected" ] || fail "校验失败：SHA256 与正式版本不一致。"
}
run_daemon_check() {
  local binary=$1
  "$binary" daemon check "$ENV_ID" >"$BOOTSTRAP_DIR/preflight.log" 2>&1 ||
    fail "kk-cli daemon check $ENV_ID failed; check the card configuration and rerun the command."
}
run_daemon_bind() {
  local output detail
  PHASE_CODE=bind
  if output=$(builtin printf '%s\n' "$BIND_CODE" | "$STAGED_BINARY" daemon bind --studio "$STUDIO" --env "$ENV_ID" 2>&1); then
    unset BIND_CODE
    CARD_BOUND=true
    return
  fi
  if [[ $output == *BIND_CODE_INVALID* ]]; then
    unset BIND_CODE
    fail "安装命令已失效（已使用、已过期或已被新复制的命令取代），请在 Studio 中重新复制安装命令后运行。"
  fi
  detail=${output%%$'\n'*}
  detail=${detail//[[:cntrl:]]/}
  detail=${detail//"$BIND_CODE"/[已脱敏]}
  unset BIND_CODE
  fail "绑定环境失败。请检查 Studio 地址与网络；若服务正在运行，请先停止该环境后重试，并确认安装命令仍有效。kk-cli 错误：${detail:-未提供错误详情。}"
}
extract_release() {
  local paths path version_output
  [ -s "$DOWNLOADED_ARCHIVE" ] || fail "校验失败：下载的发行归档为空。"
  paths=$(tar -tzf "$DOWNLOADED_ARCHIVE") || fail "校验失败：发行归档无法列出。"
  while IFS= read -r path; do
    case "$path" in
      /* | ../* | .. | */../* | */.. | *\\* | *:*) fail "校验失败：发行归档包含不安全路径。" ;;
    esac
  done <<<"$paths"
  mkdir -p "$BOOTSTRAP_DIR/extract"
  tar -xzf "$DOWNLOADED_ARCHIVE" -C "$BOOTSTRAP_DIR/extract" || fail "校验失败：发行归档无法解包。"
  STAGED_BINARY="$BOOTSTRAP_DIR/extract/kk-cli"
  [ -x "$STAGED_BINARY" ] || fail "校验失败：发行归档缺少 Daemon 可执行文件。"
  [ -f "$BOOTSTRAP_DIR/extract/runtime/code-server/out/node/entry.js" ] ||
    fail "校验失败：发行归档缺少 code-server 入口。"
  [ -f "$BOOTSTRAP_DIR/extract/runtime-manifest.json" ] || fail "校验失败：发行归档缺少运行时清单。"
  version_output=$("$STAGED_BINARY" --version 2>&1) || fail "校验失败：下载的发行归档无法执行。"
  [ "$version_output" = "kk-cli $VERSION" ] || fail "kk-cli --version does not match resolved release tag"
}
# 独立管理副本让安装操作锁 helper 在可执行文件被替换时仍能存活。
prepare_management_copy() {
  local source=$1 binary=kk-cli
  if [ "$RELEASE_OS" = windows ]; then binary=kk-cli.exe; fi
  MGMT_DIR=$(mktemp -d "${TMPDIR:-/tmp}/kk-studio-managed.XXXXXXXX") ||
    fail "无法创建独立管理副本。"
  chmod 0700 "$MGMT_DIR"
  cp "$source/$binary" "$MGMT_DIR/$binary" || fail "无法复制独立管理程序。"
  chmod 0700 "$MGMT_DIR/$binary"
  [ -x "$MGMT_DIR/$binary" ] || fail "独立管理副本不完整。"
}
# 安装操作锁：helper 先取得内核 install.lock，再在 stdout 报一行 locked。脚本保持管道打开直到
# 受管发布与启动验证结束；脚本异常退出时管道关闭，helper 随之释放内核锁。
hold_install_lock() {
  local label=$1 ready errors status attempt
  stage "$label" lock
  ready="$BOOTSTRAP_DIR/helper.ready"
  errors="$BOOTSTRAP_DIR/helper.err"
  HELPER_FIFO="$BOOTSTRAP_DIR/helper.stdin"
  mkfifo -m 600 "$HELPER_FIFO" || fail "无法创建安装操作锁管道。"
  "$MGMT_DIR/kk-cli" install-lock hold "$ENV_ROOT" \
    <"$HELPER_FIFO" >"$ready" 2>"$errors" &
  HELPER_PID=$!
  exec 9>"$HELPER_FIFO" || fail "无法打开安装操作锁管道。"
  HELPER_FD_OPEN=true
  for ((attempt = 0; attempt <= VERIFY_TIMEOUT_SECONDS * 10; attempt++)); do
    if grep -qx 'locked' "$ready" 2>/dev/null; then
      HELPER_READY=true
      return 0
    fi
    if ! kill -0 "$HELPER_PID" 2>/dev/null; then
      status=0
      wait "$HELPER_PID" || status=$?
      HELPER_PID=
      exec 9>&- || true
      HELPER_FD_OPEN=false
      case "$status" in
        75) fail "该环境的另一个安装操作正在执行；本次未改动任何受管文件。" ;;
        *) fail "无法取得安装操作锁；本次未改动任何受管文件。" ;;
      esac
    fi
    sleep 0.1
  done
  fail "取得安装操作锁超时；本次未改动任何受管文件。"
}
release_install_lock() {
  local status=0
  if [ "$HELPER_FD_OPEN" = true ]; then
    exec 9>&- || status=1
    HELPER_FD_OPEN=false
  fi
  if [ -n "$HELPER_PID" ]; then
    wait "$HELPER_PID" || status=$?
    HELPER_PID=
    HELPER_READY=false
    if [ "$status" -ne 0 ]; then return 1; fi
  fi
  return 0
}
# 停止服务后用真实内核运行锁证明目标进程已经退出。超时或无法检查都必须失败，而不是继续替换文件。
stop_service_and_wait() {
  local label=$1 status=0
  stage "$label" stop
  if [ -e "$SERVICE_PATH" ] || { [ "$HOST_OS" = Darwin ] && launchd_loaded; }; then
    STOP_ATTEMPTED=true
    if [ "$HOST_OS" = Linux ]; then
      systemctl --user stop "$SERVICE_NAME" >/dev/null 2>&1 ||
        fail "systemd 未能停止服务；程序和配置尚未替换。"
    else
      launchctl bootout "$LAUNCHD_TARGET" >/dev/null 2>&1 ||
        fail "无法停止服务，未替换或删除任何文件。"
    fi
  fi
  PHASE_CODE=wait-lock
  "$MGMT_DIR/kk-cli" install-lock wait "$ENV_ROOT" "$VERIFY_TIMEOUT_SECONDS" ||
    status=$?
  case "$status" in
    0) ;;
    76) fail "服务停止后仍持有运行锁，未替换或删除任何受管文件。" ;;
    *) fail "无法确认服务已释放运行锁，未替换或删除任何受管文件。" ;;
  esac
}
xml_escape() {
  local value=$1 index=0 character
  while [ "$index" -lt "${#value}" ]; do
    character=${value:index:1}
    case "$character" in
      '&') printf '&amp;' ;; '<') printf '&lt;' ;; '>') printf '&gt;' ;;
      "'") printf '&apos;' ;; '"') printf '&quot;' ;; *) printf '%s' "$character" ;;
    esac
    index=$((index + 1))
  done
}
xml_string() { printf '<string>%s</string>\n' "$(xml_escape "$1")"; }
escape_exec_argument() {
  local value=$1 percent_escape='%%' dollar_escape='$$'
  value=${value//\\/\\\\}
  value=${value//\"/\\\"}
  value=${value//%/$percent_escape}
  value=${value//\$/$dollar_escape}
  printf '"%s"' "$value"
}
stage_service() {
  local daemon_binary="$INSTALLED_LIB/kk-cli"
  local arguments=("$daemon_binary" daemon start "$ENV_ID" --runtime-dir "$INSTALLED_LIB") argument line=
  if [ "$HOST_OS" = Linux ]; then
    for argument in "${arguments[@]}"; do line="$line $(escape_exec_argument "$argument")"; done
    cat >"$BOOTSTRAP_DIR/service" <<EOF
$UNIT_MARKER
[Unit]
Description=kk-studio Environment Daemon ($ENV_ID)
Wants=network-online.target
After=network-online.target
StartLimitIntervalSec=300
StartLimitBurst=5

[Service]
Type=simple
WorkingDirectory=%h
ExecStart=${line# }
Restart=on-failure
RestartSec=10
TimeoutStopSec=30
KillMode=mixed
UMask=0077
NoNewPrivileges=yes
SyslogIdentifier=kk-cli-$ENV_ID

[Install]
WantedBy=default.target
EOF
  else
    {
      printf '<?xml version="1.0" encoding="UTF-8"?>\n%s\n' "$PLIST_MARKER"
      printf '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">\n<plist version="1.0"><dict>\n<key>Label</key>\n'
      xml_string "$LAUNCHD_LABEL"
      printf '<key>ProgramArguments</key><array>\n'
      for argument in "${arguments[@]}"; do xml_string "$argument"; done
      printf '</array>\n<key>RunAtLoad</key><true/><key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>\n<key>ThrottleInterval</key><integer>10</integer>\n<key>Umask</key><integer>63</integer>\n<key>WorkingDirectory</key>\n'
      xml_string "$HOME"
      printf '<key>StandardOutPath</key>\n'; xml_string "$STDOUT_LOG"
      printf '<key>StandardErrorPath</key>\n'; xml_string "$STDERR_LOG"
      printf '</dict></plist>\n'
    } >"$BOOTSTRAP_DIR/service"
    require_cmd plutil
    plutil -lint "$BOOTSTRAP_DIR/service" >/dev/null ||
      fail "生成的 LaunchAgent 未通过校验；现有安装未改动。"
  fi
}
stage_publish_file() {
  local source=$1 directory=$2 name=$3 mode=$4
  mkdir -p "$directory"
  STAGED_FILE=$(mktemp "$directory/.$name.tmp.XXXXXXXX") || fail "无法创建待发布文件。"
  TEMP_PATHS+=("$STAGED_FILE")
  cp "$source" "$STAGED_FILE" || fail "无法复制待发布文件。"
  chmod "$mode" "$STAGED_FILE" || fail "无法设置待发布文件权限。"
}
# .work 是本卡片唯一暂存区。清理残留前必须在锁内恢复尚未被替换的旧程序。
# 新旧 lib 位于同一文件系统，发布和恢复都使用 rename。
stage_program() {
  WORK_STARTED=true
  rm -rf "$WORK_DIR" || fail "无法清理旧暂存区。"
  mkdir -m 0700 "$WORK_DIR" || fail "无法在卡片目录创建暂存区。"
  cp "$DOWNLOADED_ARCHIVE" "$WORK_DIR/archive.tar.gz" || fail "无法复制发行归档到暂存区。"
  chmod 0600 "$WORK_DIR/archive.tar.gz"
  mkdir -m 0700 "$WORK_DIR/lib" || fail "无法创建暂存程序目录。"
  tar -xzf "$WORK_DIR/archive.tar.gz" -C "$WORK_DIR/lib" ||
    fail "无法在卡片暂存区解包发行归档。"
  rm -f "$WORK_DIR/archive.tar.gz"
  [ -x "$WORK_DIR/lib/kk-cli" ] ||
    fail "暂存程序不完整。"
}
publish_program() {
  if [ -d "$INSTALLED_LIB" ]; then
    mv "$INSTALLED_LIB" "$PREVIOUS_LIB" || fail "无法暂存旧程序目录。"
  fi
  PROGRAM_PUBLISH_ATTEMPTED=true
  mv "$WORK_DIR/lib" "$INSTALLED_LIB" || fail "无法发布新程序目录。"
}
start_and_verify() {
  local attempt stable pid active
  stage '7/7 稳定性验证' start
  if [ "$HOST_OS" = Linux ]; then
    systemctl --user daemon-reload >/dev/null 2>&1 || fail "systemd 未能重新加载服务定义。"
    systemctl --user enable "$SERVICE_NAME" >/dev/null 2>&1 || fail "systemd 未能启用用户服务。"
    systemctl --user reset-failed "$SERVICE_NAME" >/dev/null 2>&1 ||
      fail "无法清除旧 systemd 失败计数；请检查用户服务管理器后重新安装。"
    systemctl --user restart "$SERVICE_NAME" >/dev/null 2>&1 || fail "systemd 未能启动服务。"
  else
    launchctl bootstrap "$LAUNCHD_DOMAIN" "$SERVICE_PATH" >/dev/null 2>&1 ||
      fail "launchd 未能加载 LaunchAgent。"
  fi
  PHASE_CODE=verify
  for ((attempt = 0; attempt <= VERIFY_TIMEOUT_SECONDS; attempt++)); do
    active=false
    if [ "$HOST_OS" = Linux ]; then
      if systemctl --user is-active --quiet "$SERVICE_NAME"; then active=true; fi
    elif pid=$(launchctl kickstart -p "$LAUNCHD_TARGET" 2>/dev/null); then
      pid=${pid//[[:space:]]/}
      case "$pid" in '' | *[!0-9]*) fail "服务启动失败：LaunchAgent 没有报告数字进程号。" ;; esac
      if kill -0 "$pid" 2>/dev/null; then active=true; fi
    fi
    if [ "$active" = true ]; then
      for ((stable = 0; stable < VERIFY_STABLE_SECONDS; stable++)); do
        sleep 1
        if [ "$HOST_OS" = Linux ]; then
          systemctl --user is-active --quiet "$SERVICE_NAME" || fail "服务启动失败：服务未能保持运行。"
        else kill -0 "$pid" 2>/dev/null || fail "服务启动失败：LaunchAgent 未能保持运行。"; fi
      done
      return 0
    fi
    if (( attempt < VERIFY_TIMEOUT_SECONDS )); then sleep 1; fi
  done
  fail "服务启动失败：服务启动后没有保持运行。"
}

parse_ipv4() {
  local octet decimal='(0|[1-9][0-9]{0,2})' pattern
  pattern="^$decimal\.$decimal\.$decimal\.$decimal$"
  [[ $1 =~ $pattern ]] || return 1
  for octet in "${BASH_REMATCH[@]:1}"; do
    (( octet <= 255 )) || return 1
  done
}
valid_studio_origin() {
  local origin=${1%/} scheme authority host port loopback=false tail fields zeros count
  local dns='^[a-zA-Z0-9_-]+(\.[a-zA-Z0-9_-]+)*\.?$'
  local ipv6='^\[([0-9a-fA-F:.]+)\](:([0-9]+))?$'
  local host_port='^([^:]+)(:([0-9]+))?$'
  local hex_group='[0-9a-fA-F]{1,4}'
  local hex_groups="^${hex_group}(:${hex_group})*$"
  local ipv6_loopback='^(0{1,4}:){7}0*1$'
  local mapped_loopback='^(0{1,4}:){5}[fF]{4}:7[fF][0-9a-fA-F]{2}:[0-9a-fA-F]{1,4}$'
  case ${origin%%://*} in
    [Hh][Tt][Tt][Pp][Ss]) scheme=https ;;
    [Hh][Tt][Tt][Pp]) scheme=http ;;
    *) return 1 ;;
  esac
  authority=${origin#*://}
  if [[ $authority =~ $ipv6 ]]; then
    host=${BASH_REMATCH[1]} port=${BASH_REMATCH[3]}
    [[ $host != :[!:]* && $host != *[!:]: ]] || return 1
    tail=${host##*:}
    if [[ $tail == *.* ]]; then
      parse_ipv4 "$tail" || return 1
      printf -v tail '%x:%x' "$((BASH_REMATCH[1] * 256 + BASH_REMATCH[2]))" "$((BASH_REMATCH[3] * 256 + BASH_REMATCH[4]))"
      host=${host%:*}:$tail
    fi
    # Expand the single compressed run so the same checks also cover mapped IPv4.
    if [[ $host == *::* ]]; then
      fields=${host/::/:}
      fields=${fields#:}
      fields=${fields%:}
      if [ -n "$fields" ]; then
        [[ $host != *:::* && ${host#*::} != *::* && $fields =~ $hex_groups ]] || return 1
        zeros=${fields//[^:]/}
        count=$((7 - ${#zeros}))
        (( count >= 2 )) || return 1
      else
        [ "$host" = :: ] || return 1
        count=8
      fi
      printf -v zeros '%*s' "$count" ''
      zeros=${zeros// /:0}
      host=${host/::/$zeros:}
      host=${host#:}
      host=${host%:}
    fi
    [[ $host =~ $hex_groups ]] || return 1
    fields=${host//[^:]/}
    [ "${#fields}" -eq 7 ] || return 1
    if [[ $host =~ $ipv6_loopback || $host =~ $mapped_loopback ]]; then
      loopback=true
    fi
  elif [[ $authority =~ $host_port ]]; then
    host=${BASH_REMATCH[1]} port=${BASH_REMATCH[3]}
    [[ $host =~ $dns ]] || return 1
    if [[ $host =~ ^[Ll][Oo][Cc][Aa][Ll][Hh][Oo][Ss][Tt]$ ]] || { [[ $host == 127.* ]] && parse_ipv4 "$host"; }; then
      loopback=true
    fi
  else
    return 1
  fi
  if [ -n "$port" ]; then
    # Remove leading zeros before bounded decimal arithmetic.
    port=${port#"${port%%[!0]*}"}
    [ -n "$port" ] && [ "${#port}" -le 5 ] && (( 10#$port <= 65535 )) || return 1
  fi
  [[ $scheme = https || $loopback = true ]]
}
cmd_install_or_update_arguments() {
  local option value LC_ALL=C
  while [ $# -gt 0 ]; do
    option=$1
    case "$option" in
      --env | --version) ;;
      --studio) [ "$ACTION" = install ] || fail "--studio is only allowed for install" ;;
      *) fail "unknown option (value not echoed)" ;;
    esac
    case "$SEEN_OPTIONS" in *"|$option|"*) fail "duplicate option: $option" ;; esac
    SEEN_OPTIONS="$SEEN_OPTIONS|$option|"
    [ $# -ge 2 ] || fail "missing value for $option"
    value=$2
    [ -n "$value" ] || fail "missing value for $option"
    case "$option" in
      --env) validate_environment_id_value "$value" ;;
      --version) VERSION=$value ;;
      --studio) STUDIO=$value ;;
    esac
    shift 2
  done
  [ -n "$ENV_ID" ] && [ -n "$VERSION" ] || fail "$ACTION requires --env and --version"
  validate_version
  if [ "$ACTION" = install ]; then
    [ -n "$BIND_CODE" ] || fail "缺少安装凭据。请在 Studio 中复制完整的安装命令后重新运行。"
    if [[ $BIND_CODE == *[[:cntrl:]]* ]] || [ "${#BIND_CODE}" -gt 4096 ]; then
      fail "安装凭据格式无效。请在 Studio 中复制完整的安装命令后重新运行。"
    fi
    valid_studio_origin "$STUDIO" || fail "--studio 必须是 HTTPS origin，或回环地址的 HTTP origin。"
  fi
}
cmd_uninstall_arguments() {
  local option
  while [ $# -gt 0 ]; do
    option=$1
    case "$option" in
      --env)
        [ -z "$ENV_ID" ] || fail "duplicate option: --env"
        [ $# -ge 2 ] || fail "missing value for --env"
        validate_environment_id_value "$2"
        shift 2 ;;
      --delete-card-data)
        [ "$DELETE_CARD_DATA" = false ] || fail "duplicate option: --delete-card-data"
        DELETE_CARD_DATA=true
        shift ;;
      *) fail "unknown option (value not echoed)" ;;
    esac
  done
  [ -n "$ENV_ID" ] || fail "uninstall requires --env <UUID>"
}
check_existing_program() {
  if [ "$ACTION" = install ]; then
    if { [ -e "$INSTALLED_LIB" ] || needs_program_restore; } && [ ! -f "$SERVICE_PATH" ] &&
      ! { [ "$HOST_OS" = Darwin ] && launchd_loaded; }; then
      ownership_conflict "program directory exists without the owned service"
    fi
  else
    [ -d "$INSTALLED_LIB" ] || needs_program_restore || fail "未安装：缺少受管程序目录。"
  fi
}
cmd_install_or_update() {
  local operation=$1 staged_service existing_card=false
  ACTION_LABEL=安装
  if [ "$operation" = update ]; then ACTION_LABEL=更新; fi
  stage '1/7 检查环境与输入' input
  require_manager
  require_ownership
  if [ "$operation" = update ]; then
    [ -d "$ENV_ROOT" ] || fail "未安装：update 只能更新已有的受管安装。"
  fi
  check_existing_program
  check_managed_paths
  if [ -d "$ENV_ROOT" ]; then existing_card=true; fi
  stage '2/7 解析版本' version
  resolve_release_platform
  download_daemon
  extract_release
  if [ "$operation" = update ]; then
    run_daemon_check "$STAGED_BINARY"
  elif [ "$existing_card" = false ]; then
    # The binding command creates the card directory; the install-lock helper needs it.
    run_daemon_bind
  fi
  prepare_management_copy "$BOOTSTRAP_DIR/extract"
  stage_service
  hold_install_lock '5/7 取得操作锁'
  require_ownership
  ensure_private_root "$INSTALL_ROOT"
  ensure_private_root "$INSTALL_ROOT/environments"
  ensure_private_root "$ENV_ROOT"
  check_managed_paths
  check_existing_program
  if needs_program_restore; then
    PHASE_CODE=restore
    RECOVERY_REQUIRED=true
    check_private_directory "$PREVIOUS_LIB"
    [ -f "$PREVIOUS_LIB/kk-cli" ] && [ -x "$PREVIOUS_LIB/kk-cli" ] &&
      [ ! -L "$PREVIOUS_LIB/kk-cli" ] || fail "恢复目录缺少受管可执行文件。"
    restore_program || fail "无法恢复旧程序目录。"
    PHASE_CODE=lock
  fi
  stage_program
  stage_publish_file "$BOOTSTRAP_DIR/service" "${SERVICE_PATH%/*}" service 0644
  staged_service=$STAGED_FILE
  stop_service_and_wait '6/7 停止发布启动'
  if [ "$operation" = install ] && [ "$existing_card" = true ]; then
    run_daemon_bind
  fi
  PHASE_CODE=validate
  run_daemon_check "$STAGED_BINARY"
  PHASE_CODE=publish
  publish_program
  mv -f "$staged_service" "$SERVICE_PATH" || fail "无法发布受管服务定义。"
  if [ "$HOST_OS" = Darwin ]; then
    : >>"$STDOUT_LOG"
    : >>"$STDERR_LOG"
    chmod 0600 "$STDOUT_LOG" "$STDERR_LOG"
  fi
  start_and_verify
  PHASE_CODE=done
  if [ "$operation" = install ]; then
    SUCCESS_OUTPUT="安装完成，服务已启动。回到 Studio，环境显示「已连接」后即可使用。"
  else
    SUCCESS_OUTPUT="KK Studio 环境更新完成：程序/服务定义已替换；卡片数据未改动。

请返回 Studio，确认环境状态为 READY。"
  fi
}
cmd_status() {
  ACTION_LABEL=检查
  if [ ! -d "$ENV_ROOT" ]; then
    echo "未安装：找不到该卡片环境的受管目录。" >&2
    return 1
  fi
  if [ ! -e "$SERVICE_PATH" ] && ! { [ "$HOST_OS" = Darwin ] && launchd_loaded; }; then
    echo "未安装：找不到该卡片环境的受管服务。" >&2
    return 1
  fi
  check_managed_paths
  require_ownership
  if [ "$HOST_OS" = Linux ]; then
    local code=0
    systemctl --user --no-pager status "$SERVICE_NAME" || code=$?
    case "$code" in 0 | 3) ;; *) fail "systemctl status failed ($code)" ;; esac
    if command -v journalctl >/dev/null 2>&1; then journalctl --user --no-pager -n 20 -u "$SERVICE_NAME"; fi
    if [ -f "$LAST_OPERATION" ]; then cat "$LAST_OPERATION"; fi
    systemctl --user is-active --quiet "$SERVICE_NAME" || return 3
  else
    local loaded=false path
    if launchctl print "$LAUNCHD_TARGET"; then loaded=true; fi
    for path in "$STDOUT_LOG" "$STDERR_LOG"; do
      if [ -e "$path" ] || [ -L "$path" ]; then check_file "$path" true; tail -n 20 "$path"; fi
    done
    if [ -f "$LAST_OPERATION" ]; then cat "$LAST_OPERATION"; fi
    [ "$loaded" = true ] || return 3
  fi
}
remove_card_data() {
  local path name
  # The current operation lock remains held. Keep both lock files and the result record so the
  # installer never unlinks a live lock inode or races another operation by recreating it.
  for path in "$ENV_ROOT"/* "$ENV_ROOT"/.[!.]* "$ENV_ROOT"/..?*; do
    [ -e "$path" ] || [ -L "$path" ] || continue
    name=${path##*/}
    case "$name" in daemon.lock | install.lock | last-operation.json) continue ;; esac
    rm -rf "$path" || fail "无法删除卡片数据：$path"
  done
}
cmd_uninstall() {
  ACTION_LABEL=卸载
  stage '1/3 检查环境与输入' input
  if [ ! -d "$ENV_ROOT" ]; then
    echo "KK Studio 环境未安装受管服务。配置、凭据与用户数据均已保留。"
    return 0
  fi
  check_managed_paths
  local has_service=false
  if [ -e "$SERVICE_PATH" ] || { [ "$HOST_OS" = Darwin ] && launchd_loaded; }; then
    has_service=true
  fi
  if needs_program_restore; then
    RECOVERY_REQUIRED=true
    fail "找不到当前安装程序；请先恢复程序再卸载。"
  fi
  # 只有配置/数据而没有服务定义或程序时无事可做；服务已被移除但 lib 仍残留时仍要完成清理。
  if [ "$has_service" = false ] && [ ! -d "$INSTALLED_LIB" ]; then
    if [ "$DELETE_CARD_DATA" = true ]; then
      fail "无法取得卡片操作锁；受管程序不存在，未删除任何卡片数据。"
    fi
    echo "KK Studio 环境未安装受管服务。配置、凭据与用户数据均已保留。"
    return 0
  fi
  if [ "$has_service" = true ]; then require_ownership; fi
  [ -d "$INSTALLED_LIB" ] || fail "找不到当前安装程序，无法取得独立管理副本；未删除任何文件。"
  resolve_release_platform
  bootstrap_directory
  prepare_management_copy "$INSTALLED_LIB"
  hold_install_lock '2/3 取得操作锁'
  check_managed_paths
  require_ownership
  if needs_program_restore; then
    RECOVERY_REQUIRED=true
    fail "找不到当前安装程序；请先恢复程序再卸载。"
  fi
  stop_service_and_wait '3/3 停止并移除服务'
  if [ "$HOST_OS" = Linux ] && [ -f "$SERVICE_PATH" ]; then
    # Keep the verified definition in place until systemd removes its enable links.
    PHASE_CODE=disable
    systemctl --user disable "$SERVICE_NAME" >/dev/null 2>&1 ||
      fail "systemd 未能禁用用户服务，未删除受管服务定义或程序。"
  fi
  PHASE_CODE=publish
  rm -rf "$WORK_DIR" || fail "无法清理受管暂存。"
  rm -f "$SERVICE_PATH" || fail "无法移除受管服务定义。"
  rm -rf "$INSTALLED_LIB" || fail "无法移除受管程序目录。"
  if [ "$DELETE_CARD_DATA" = true ]; then remove_card_data; fi
  if [ "$HOST_OS" = Linux ]; then systemctl --user daemon-reload >/dev/null 2>&1 || true; fi
  PHASE_CODE=done
  if [ "$DELETE_CARD_DATA" = true ]; then
    SUCCESS_OUTPUT="KK Studio 环境已卸载，受管服务、程序与卡片数据已移除（操作锁文件和诊断记录保留）。"
  else
    SUCCESS_OUTPUT="KK Studio 环境已卸载，受管服务和程序已移除。

配置、凭据、技能与用户数据已保留。"
  fi
}

main() {
  local action=${1:-help}
  [ $# -gt 0 ] && shift
  case "$action" in
    help | --help | -h)
      [ $# -eq 0 ] || fail "help accepts no options"
      usage
      return 0 ;;
    install | update)
      if [ $# -eq 1 ] && { [ "$1" = --help ] || [ "$1" = -h ]; }; then usage; return 0; fi ;;
    status) ;;
    uninstall) ;;
    *) fail "unknown command (value not echoed)" ;;
  esac
  [ -n "${HOME:-}" ] || fail "HOME must be set"
  while [ "$HOME" != / ] && [ "${HOME%/}" != "$HOME" ]; do HOME=${HOME%/}; done
  absolute_path "$HOME" HOME
  HOST_OS=$(uname -s)
  case "$HOST_OS" in Linux | Darwin) ;; *) fail "unsupported operating system: $HOST_OS" ;; esac
  local value
  for value in "$VERIFY_TIMEOUT_SECONDS" "$VERIFY_STABLE_SECONDS"; do
    case "$value" in '' | *[!0-9]*) fail "verification windows must be non-negative decimal integers" ;; esac
  done
  VERIFY_TIMEOUT_SECONDS=$((10#$VERIFY_TIMEOUT_SECONDS))
  VERIFY_STABLE_SECONDS=$((10#$VERIFY_STABLE_SECONDS))
  case "$action" in
    install | update)
      ACTION=$action
      cmd_install_or_update_arguments "$@" ;;
    status)
      [ $# -eq 2 ] && [ "$1" = --env ] || fail "$action requires exactly --env <UUID>"
      validate_environment_id_value "$2"
      ACTION=status ;;
    uninstall)
      ACTION=uninstall
      cmd_uninstall_arguments "$@" ;;
  esac
  INSTALL_ROOT="$HOME/.kk-studio"
  ENV_ROOT="$INSTALL_ROOT/environments/$ENV_ID"
  INSTALLED_LIB="$ENV_ROOT/lib"
  WORK_DIR="$ENV_ROOT/.work"
  PREVIOUS_LIB="$WORK_DIR/previous-lib"
  LAST_OPERATION="$ENV_ROOT/last-operation.json"
  STDOUT_LOG="$ENV_ROOT/daemon.stdout.log"
  STDERR_LOG="$ENV_ROOT/daemon.stderr.log"
  OPERATION_ID=$(new_operation_id)
  # 在线更新作业传入自己的 operationId，使固定 last-operation.json 能与发起它的控制命令对应；
  # 非法值忽略，人工命令始终使用本地生成的身份。
  if [ -n "${KK_STUDIO_UPDATE_OPERATION_ID:-}" ] &&
    [[ $KK_STUDIO_UPDATE_OPERATION_ID =~ $UUID_PATTERN ]]; then
    OPERATION_ID=$KK_STUDIO_UPDATE_OPERATION_ID
  fi
  if [ -n "$VERSION" ]; then VERSION_JSON=$(printf '"%s"' "$VERSION"); fi
  case "$HOST_OS" in
    Linux)
      SERVICE_NAME="$SERVICE_PREFIX-$ENV_ID.service"
      SERVICE_PATH="$HOME/.config/systemd/user/$SERVICE_NAME"
      SERVICE_MARKER=$UNIT_MARKER ;;
    Darwin)
      LAUNCHD_LABEL="$LAUNCHD_PREFIX.$ENV_ID"
      LAUNCHD_DOMAIN="gui/$(id -u)"
      LAUNCHD_TARGET="$LAUNCHD_DOMAIN/$LAUNCHD_LABEL"
      SERVICE_PATH="$HOME/Library/LaunchAgents/$LAUNCHD_LABEL.plist"
      SERVICE_MARKER=$PLIST_MARKER ;;
  esac
  case "$ACTION" in
    install | update)
      reject_unsupported_baseline
      cmd_install_or_update "$ACTION" ;;
    status) cmd_status ;;
    uninstall)
      reject_unsupported_baseline
      cmd_uninstall ;;
  esac
}
main "$@"
