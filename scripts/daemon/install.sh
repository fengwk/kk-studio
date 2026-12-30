#!/usr/bin/env bash
# Official-release-only, per-environment installer for the Environment Daemon.
# One installation is one Studio card: every managed path and OS service is scoped by its
# canonical environment selector. Bash 3.2 / GNU and BSD utilities. Card semantics are validated by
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
SELECTOR=
DELETE_CARD_DATA=false
CARD_DELETED=false
VERSION=
STUDIO=
CARD_BOUND=false
HOST_OS=
INSTALL_ROOT=
ENVS_ROOT=
ENV_ROOT=
INSTALLED_LIB=
WORK_DIR=
PREVIOUS_LIB=
INSTALL_LAUNCHER=
OLD_VERSION=
TRANSACTION_STARTED=
UPDATE_ROLLED_BACK=false
ROLLBACK_ONLINE=false
WORK_STARTED=false
RECOVERY_REQUIRED=false
PRESERVE_OPERATION_RECORD=false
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
STAGED_LAUNCHER=
DOWNLOADED_ARCHIVE=
OPERATION_ID=
PHASE='1/7 检查环境与输入'
PHASE_CODE=input
FAILURE_REASON=
STOP_ATTEMPTED=false
SERVICE_WAS_RUNNING=false
SERVICE_RESUMED=false
PROGRAM_PUBLISH_ATTEMPTED=false
HELPER_PID=
HELPER_FD_OPEN=false
HELPER_READY=false
TEMP_PATHS=()
SUCCESS_OUTPUT=
VERIFY_TIMEOUT_SECONDS=${DAEMON_VERIFY_TIMEOUT_SECONDS:-30}
VERIFY_STABLE_SECONDS=${DAEMON_VERIFY_STABLE_SECONDS:-3}
UPGRADE_READY_TIMEOUT_SECONDS=120
UPGRADE_STABLE_SECONDS=60
LIVE_MARKER_MAX_AGE_SECONDS=10

usage() {
  cat <<'EOF'
Usage: bash install.sh install --env <deploymentUUID>.<environmentId> --version <version> --studio <origin>
       bash install.sh update --env <deploymentUUID>.<environmentId> --version <version>
       bash install.sh status --env <deploymentUUID>.<environmentId>
       bash install.sh uninstall --env <deploymentUUID>.<environmentId> [--delete-card-data]
       bash install.sh help

Installs, updates, inspects or removes the official Environment Daemon of exactly one Studio
card. The --env selector is a lowercase deployment UUID, a dot and a canonical positive int64
environment number. Cards with the same number from different deployments use separate directories
and services. All local installation, update,
binding and uninstall operations are serialized by a single outer lock
(~/.kk-studio/environments/install.lock).

install binds the card to --studio before installing the program and service. It reads
KK_STUDIO_BIND_CODE once from the environment and passes it to kk-cli only through standard input.
If binding fails during reinstall, the installer tries to restart the original service if it was
running before the installer stopped it. Failures after successful binding do not restart it.
update validates the existing card with `kk-cli daemon check` without rebinding it.
The release must be named explicitly by --version; no mutable "latest" release is resolved.

Fixed layout (0700 directories, 0600 files):
  ~/.kk-studio/environments/install.lock
  ~/.kk-studio/environments/<selector>/{daemon.lock,lib/,ide/,.work/,
  managed-launcher.sh,last-operation.json}

Service logs on Linux: journalctl --user -u kk-cli-<selector>.service
Service logs on macOS: daemon.stdout.log and daemon.stderr.log in the environment directory.

Installation operations are serialized by a kernel lock (install.lock) held through a separate
temporary helper copy: no PID guessing, stale lock directory or flock command is used, and the
helper never loads the library that is about to be replaced. A busy card is reported, not waited on.

There is no historical program or operation log directory. Before stopping for an update, the
installer durably stages the verified program, old program and only the daemon configuration cache
and invocation journal. The managed service launcher restores these if a published update is
interrupted or does not prove a stable live connection; it refuses recovery while another
installation operation holds the card lock. .work/managed-transaction-result records one bounded
failure and whether the old program was proven online. last-operation.json holds at most one
bounded installer diagnostic record without secrets.

Uninstall stops and removes only this card's service, program and skills/ directory; configuration,
credentials and other user data remain by default. Pass --delete-card-data to explicitly remove
this card's entire directory. It does not delete the Studio card.

Status exits 0 when the service is active/loaded, 1 when it is absent, 3 when it is installed
but inactive/not loaded. Loaded is not a running-process check.
DAEMON_VERIFY_TIMEOUT_SECONDS=30 and DAEMON_VERIFY_STABLE_SECONDS=3 (integers in the range 0 to 3600)
control fresh-install startup and stability windows (0 checks immediately). Managed updates wait up to
120 seconds for a fresh .work/managed-live marker and require the same version, PID and generation
to remain current for 60 seconds.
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
check_managed_paths() {
  local path
  check_private_directory "$INSTALL_ROOT"
  check_private_directory "$INSTALL_ROOT/environments"
  check_private_directory "$ENV_ROOT"
  for path in "$INSTALLED_LIB" "$ENV_ROOT/ide" "$WORK_DIR"; do
    check_private_directory "$path"
  done
  if [ -e "$INSTALL_LAUNCHER" ] || [ -L "$INSTALL_LAUNCHER" ]; then
    check_file "$INSTALL_LAUNCHER" true
  fi
  for path in "$LAST_OPERATION" "$STDOUT_LOG" "$STDERR_LOG"; do
    if [ -e "$path" ] || [ -L "$path" ]; then check_file "$path" true; fi
  done
}

valid_selector() {
  local LC_ALL=C number=${1#*.}
  [[ $1 =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.[1-9][0-9]{0,18}$ ]] &&
    [[ ${#number} -lt 19 || $number < 9223372036854775808 ]]
}
validate_selector() {
  valid_selector "$1" ||
    fail "--env requires a lowercase deployment UUID and positive int64 environmentId separated by a dot (value not echoed)"
  SELECTOR=$1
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
  local operation_id=$1 action=$2 version=$3 phase=$4 result=$5
  local version_json=null code=null timestamp json temporary
  if [ -n "$version" ]; then version_json="\"$version\""; fi
  if [ "$result" = failed ]; then code="\"$phase\""; fi
  if [ ! -d "$ENV_ROOT" ]; then
    echo "无法写入本机诊断记录：受管目录不存在。" >&2
    return 1
  fi
  timestamp=$(( $(date +%s) * 1000 ))
  json=$(printf '{"operationId":"%s","type":"%s","targetVersion":%s,"phase":"%s","result":"%s","time":%s,"errorCode":%s}' \
    "$operation_id" "$action" "$version_json" "$phase" "$result" "$timestamp" "$code")
  if (( ${#json} > 4096 )); then
    echo "无法写入本机诊断记录：记录超出上限。" >&2
    return 1
  fi
  install_lock_held || return 1
  temporary="$ENV_ROOT/.last-operation.json.tmp.$$"
  if ! printf '%s\n' "$json" >"$temporary" || ! chmod 0600 "$temporary" || ! install_lock_held || ! mv -f "$temporary" "$LAST_OPERATION"; then
    echo "无法写入本机诊断记录：$LAST_OPERATION" >&2
    rm -f "$temporary"
    return 1
  fi
  return 0
}
write_transaction_last_operation() {
  local terminal_phase=rollback-offline
  if [ "$3" = true ]; then terminal_phase=rollback-online; fi
  write_last_operation "$1" update "$2" "$terminal_phase" failed
}
needs_program_restore() {
  [ ! -e "$INSTALLED_LIB" ] && [ ! -L "$INSTALLED_LIB" ] &&
    { [ -e "$PREVIOUS_LIB" ] || [ -L "$PREVIOUS_LIB" ]; }
}
# Only called under install.lock after ownership and managed path checks. The caller checks
# that lib/ is absent, so mv cannot nest previous-lib inside an existing directory.
restore_program() {
  RECOVERY_REQUIRED=true
  if install_lock_held && mv "$PREVIOUS_LIB" "$INSTALLED_LIB"; then
    RECOVERY_REQUIRED=false
    return 0
  fi
  return 1
}
install_lock_held() {
  [ "$HELPER_READY" = true ] && kill -0 "$HELPER_PID" 2>/dev/null
}
require_install_lock() {
  install_lock_held || fail "安装操作锁已失效，已停止本次操作。"
}
read_transaction_line() {
  local LC_ALL=C file=$1 bytes line
  [ -f "$file" ] && [ ! -L "$file" ] || return 1
  bytes=$(wc -c <"$file") && [ "$bytes" -le 384 ] || return 1
  IFS= read -r line <"$file" || return 1
  # The first line and its newline must account for the entire file.
  [ "$bytes" -eq "$((${#line} + 1))" ] || return 1
  printf '%s' "$line"
}
abort_upgrade() {
  if [ -f "$WORK_DIR/managed-transaction" ]; then
    local line txn_schema txn_phase txn_target txn_old txn_owner txn_boot txn_operation_id txn_started
    if ! line=$(read_transaction_line "$WORK_DIR/managed-transaction") ||
      ! IFS='|' read -r txn_schema txn_phase txn_target txn_old txn_owner txn_boot txn_operation_id txn_started <<<"$line" ||
      [ "$txn_owner" != "$$" ] ||
      [ "$txn_operation_id" != "$OPERATION_ID" ] || [ "$txn_started" != "$TRANSACTION_STARTED" ]; then
      RECOVERY_REQUIRED=true
      PRESERVE_OPERATION_RECORD=true
      return 0
    fi
    install_lock_held || return 1
    case "$txn_phase" in
      swap-started | candidate-pending | candidate-started | rolling-back)
        if rollback_update; then
          FAILURE_REASON="${FAILURE_REASON:+$FAILURE_REASON }已恢复旧程序（Studio 在线确认：$ROLLBACK_ONLINE）。"
        else
          RECOVERY_REQUIRED=true
          if ! grep -Eq "^failed rollback online=(true|false) target=$txn_target previous=$txn_old operationId=$txn_operation_id$" "$WORK_DIR/managed-transaction-result" 2>/dev/null; then
            PRESERVE_OPERATION_RECORD=true
            PHASE_CODE=rollback
          fi
          FAILURE_REASON="${FAILURE_REASON:+$FAILURE_REASON }自动恢复未完成；已保留事务供下次启动继续恢复。"
        fi
        ;;
      prepared)
        rm -f "$WORK_DIR/managed-transaction"
        install_lock_held || return 1
        rm -rf "$PREVIOUS_LIB" "$WORK_DIR/rollback-state"
        resume_stopped_service
        ;;
    esac
  fi
}
clean_staging() {
  local code=$1 path cleanup_failed=false
  for path in ${TEMP_PATHS[@]+"${TEMP_PATHS[@]}"}; do
    if ! rm -f "$path"; then cleanup_failed=true; fi
  done
  if [ "$WORK_STARTED" = true ] && install_lock_held; then
    if [ "$RECOVERY_REQUIRED" = false ] && needs_program_restore && ! restore_program; then
      PHASE_CODE=restore
      FAILURE_REASON="${FAILURE_REASON:+$FAILURE_REASON }无法恢复旧程序目录。"
      return 1
    fi
    if [ "$RECOVERY_REQUIRED" = false ]; then
      if { [ "$code" -eq 0 ] && [ "$ACTION" = update ] && [ -f "$WORK_DIR/managed-live" ]; } ||
        { [ "$UPDATE_ROLLED_BACK" = true ] && [ -f "$WORK_DIR/managed-transaction-result" ]; }; then
        for path in "$WORK_DIR"/* "$WORK_DIR"/.[!.]* "$WORK_DIR"/..?*; do
          [ -e "$path" ] || [ -L "$path" ] || continue
          [ "$path" = "$WORK_DIR/managed-live" ] && continue
          if [ "$UPDATE_ROLLED_BACK" = true ] && [ "$path" = "$WORK_DIR/managed-transaction-result" ]; then continue; fi
          install_lock_held || return 1
          if ! rm -rf "$path"; then cleanup_failed=true; fi
        done
      elif ! install_lock_held || ! rm -rf "$WORK_DIR"; then
        cleanup_failed=true
      fi
    fi
  fi
  if [ "$cleanup_failed" = true ]; then
    if [ "$code" -eq 0 ]; then
      PHASE='清理受管暂存'
      PHASE_CODE=cleanup
      FAILURE_REASON='受管暂存未能完全清理。'
    fi
    return 1
  fi
}
record_operation() {
  local result=succeeded
  if [ "$CARD_DELETED" = true ] || [ "$PRESERVE_OPERATION_RECORD" = true ]; then return 0; fi
  if [ "$1" -ne 0 ]; then result=failed; fi
  write_last_operation "$OPERATION_ID" "$ACTION" "$VERSION" "$PHASE_CODE" "$result"
}
release_resources() {
  local code=0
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
  return "$code"
}
report_outcome() {
  local code=$1 published=$2 failure=$FAILURE_REASON
  if [ "$code" -eq 0 ] && [ -n "$SUCCESS_OUTPUT" ]; then
    printf '%s\n' "$SUCCESS_OUTPUT"
  fi
  if [ "$code" -ne 0 ] && [ "$ACTION" != status ] && [ "$ACTION" != help ]; then
    echo "${ACTION_LABEL}失败 [${PHASE}]：${failure:-该阶段操作未完成。}" >&2
    if [ "$RECOVERY_REQUIRED" = true ] && needs_program_restore; then
      echo "当前程序目录缺失，未清理恢复目录：$PREVIOUS_LIB" >&2
      printf '下一步：修正恢复目录或其父目录的问题后，重新执行 bash install.sh update --env %s --version <version>；不要删除 .work。\n' "$SELECTOR" >&2
    elif [ "$UPDATE_ROLLED_BACK" = true ]; then
      echo "升级失败后已恢复旧程序；Studio 在线确认：$ROLLBACK_ONLINE。" >&2
    elif [ "$published" = true ]; then
      echo "新程序已发布；升级事务仍待恢复：$WORK_DIR/managed-transaction" >&2
    elif [ "$SERVICE_RESUMED" = true ]; then
      echo "已请求重新启动原服务，请在 Studio 确认连接状态。" >&2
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
}
cleanup() {
  local code=$? published=false
  trap - EXIT
  trap '' INT TERM
  # EXIT traps still honor errexit; never let one cleanup failure skip lock/temp release or diagnostics.
  set +e
  if [ "$code" -eq 0 ] && [ -n "$FAILURE_REASON" ]; then code=1; fi
  if [ "$PROGRAM_PUBLISH_ATTEMPTED" = true ] && [ ! -e "$WORK_DIR/lib" ] && [ -d "$INSTALLED_LIB" ]; then
    published=true
  fi
  if [ "$code" -ne 0 ] && [ "$ACTION" = update ] && [ -n "$TRANSACTION_STARTED" ] && install_lock_held; then
    abort_upgrade
  fi
  if ! clean_staging "$code" && [ "$code" -eq 0 ]; then code=1; fi
  if [ "$HELPER_READY" = true ]; then
    install_lock_held && record_operation "$code" || code=1
  fi
  release_resources || code=1
  report_outcome "$code" "$published"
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
# Ownership requires the current user, the exact marker and the selector-scoped program/config paths;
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
    grep -Fq -- "$INSTALL_LAUNCHER" "$SERVICE_PATH" &&
      grep -Fq -- 'daemon start' "$INSTALL_LAUNCHER" ||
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
launchd_main_pid() {
  local details
  details=$(LC_ALL=C launchctl print "$1" 2>/dev/null) || return 1
  # Only the service-level PID, not a PID in one of the nested sections.
  printf '%s\n' "$details" | awk '/^\tpid = [1-9][0-9]*$/ { pid = $3; count++ } END { if (count != 1) exit 1; print pid }'
}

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
  expected=$(cat "$checksum"; printf x)
  expected=${expected%x}
  pattern=${asset//./\\.}
  pattern=${pattern//+/\\+}
  pattern="^([0-9a-f]{64})  ${pattern}"$'\n''$'
  [[ $expected =~ $pattern ]] || fail "校验失败：SHA256 文件格式无效。"
  expected=${expected%% *}
  if command -v sha256sum >/dev/null 2>&1; then actual=$(sha256sum "$DOWNLOADED_ARCHIVE");
  else require_cmd shasum; actual=$(shasum -a 256 "$DOWNLOADED_ARCHIVE"); fi
  [ "${actual%% *}" = "$expected" ] || fail "校验失败：SHA256 与正式版本不一致。"
}
run_daemon_check() {
  local binary=$1
  "$binary" daemon check "$SELECTOR" >"$BOOTSTRAP_DIR/preflight.log" 2>&1 ||
    fail "kk-cli daemon check $SELECTOR failed; check the card configuration and rerun the command."
}
run_daemon_bind() {
  local output detail
  local bind_args=(daemon bind --studio "$STUDIO" --env "$SELECTOR")
  if [ "$HELPER_READY" = true ]; then
    bind_args+=(--install-lock-held)
  fi
  PHASE_CODE=bind
  if output=$(builtin printf '%s\n' "$BIND_CODE" | "$STAGED_BINARY" "${bind_args[@]}" 2>&1); then
    unset BIND_CODE
    CARD_BOUND=true
    return
  fi
  if [[ $output == *BIND_CODE_INVALID* ]]; then
    unset BIND_CODE
    resume_stopped_service
    fail "安装命令已失效（已使用、已过期或已被新复制的命令取代），请在 Studio 中重新复制安装命令后运行。"
  fi
  detail=${output%%$'\n'*}
  detail=${detail//[[:cntrl:]]/}
  detail=${detail//"$BIND_CODE"/[已脱敏]}
  unset BIND_CODE
  resume_stopped_service
  fail "无法与 Studio 完成连接。请确认这台电脑可以访问 ${STUDIO} 后重新运行安装命令。详细信息：${detail:-未提供错误详情。}"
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
  local label=$1 ready errors status attempt HELPER_FIFO
  stage "$label" lock
  ready="$BOOTSTRAP_DIR/helper.ready"
  errors="$BOOTSTRAP_DIR/helper.err"
  HELPER_FIFO="$BOOTSTRAP_DIR/helper.stdin"
  mkfifo -m 600 "$HELPER_FIFO" || fail "无法创建安装操作锁管道。"
  "$MGMT_DIR/kk-cli" install-lock hold "$ENVS_ROOT" \
    <"$HELPER_FIFO" >"$ready" 2>"$errors" &
  HELPER_PID=$!
  exec 9>"$HELPER_FIFO" || fail "无法打开安装操作锁管道。"
  HELPER_FD_OPEN=true
  for ((attempt = 0; attempt <= VERIFY_TIMEOUT_SECONDS * 10; attempt++)); do
    if grep -qx 'locked' "$ready" 2>/dev/null; then
      HELPER_READY=true
      require_install_lock
      return 0
    fi
    if ! kill -0 "$HELPER_PID" 2>/dev/null; then
      status=0
      wait "$HELPER_PID" || status=$?
      HELPER_PID=
      exec 9>&- || true
      HELPER_FD_OPEN=false
      case "$status" in
        75) fail "本机另一个安装操作正在执行；本次未改动任何受管文件。" ;;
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
      if systemctl --user is-active --quiet "$SERVICE_NAME" >/dev/null 2>&1; then
        SERVICE_WAS_RUNNING=true
      fi
      require_install_lock
      systemctl --user stop "$SERVICE_NAME" >/dev/null 2>&1 ||
        fail "systemd 未能停止服务；程序和配置尚未替换。"
    else
      if launchd_loaded; then
        SERVICE_WAS_RUNNING=true
        require_install_lock
        launchctl bootout "$LAUNCHD_TARGET" >/dev/null 2>&1 ||
          fail "无法停止服务，未替换或删除任何文件。"
      fi
    fi
  fi
  require_install_lock
  PHASE_CODE=wait-lock
  "$MGMT_DIR/kk-cli" install-lock wait "$ENV_ROOT" "$VERIFY_TIMEOUT_SECONDS" ||
    status=$?
  case "$status" in
    0) require_install_lock ;;
    76) fail "服务停止后仍持有运行锁，未替换或删除任何受管文件。" ;;
    *) fail "无法确认服务已释放运行锁，未替换或删除任何受管文件。" ;;
  esac
}
service_start() {
  install_lock_held || return 1
  if [ "$HOST_OS" = Linux ]; then
    systemctl --user start "$SERVICE_NAME" >/dev/null 2>&1
  else
    launchctl bootstrap "$LAUNCHD_DOMAIN" "$SERVICE_PATH" >/dev/null 2>&1
  fi
}
# macOS bootout 在服务未加载时返回非零，回滚路径忽略该状态；Linux stop 失败必须计入回滚状态。
service_stop_for_rollback() {
  if [ "$HOST_OS" = Linux ]; then
    systemctl --user stop "$SERVICE_NAME" >/dev/null 2>&1
  else
    launchctl bootout "$LAUNCHD_TARGET" >/dev/null 2>&1 || true
  fi
}
resume_stopped_service() {
  [ "$SERVICE_WAS_RUNNING" = true ] || return 0
  if service_start; then SERVICE_RESUMED=true; fi
  if [ "$SERVICE_RESUMED" = false ]; then
    echo "原服务未能重新启动，请修正问题后重新运行安装命令。" >&2
  fi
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
  local arguments=("$INSTALL_LAUNCHER" "$ENV_ROOT" "$SELECTOR") argument line=
  if [ "$HOST_OS" = Linux ]; then
    for argument in "${arguments[@]}"; do line="$line $(escape_exec_argument "$argument")"; done
    cat >"$BOOTSTRAP_DIR/service" <<EOF
$UNIT_MARKER
[Unit]
Description=kk-studio Environment Daemon ($SELECTOR)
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
SyslogIdentifier=kk-cli-$SELECTOR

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
  require_install_lock
  WORK_STARTED=true
  rm -rf "$WORK_DIR" || fail "无法清理旧暂存区。"
  require_install_lock
  mkdir -m 0700 "$WORK_DIR" || fail "无法在卡片目录创建暂存区。"
  # 仅在检查点确认锁助手存活，不能阻止命令执行途中失锁。
  require_install_lock
  cp "$DOWNLOADED_ARCHIVE" "$WORK_DIR/archive.tar.gz" || fail "无法复制发行归档到暂存区。"
  require_install_lock
  chmod 0600 "$WORK_DIR/archive.tar.gz"
  require_install_lock
  mkdir -m 0700 "$WORK_DIR/lib" || fail "无法创建暂存程序目录。"
  require_install_lock
  tar -xzf "$WORK_DIR/archive.tar.gz" -C "$WORK_DIR/lib" ||
    fail "无法在卡片暂存区解包发行归档。"
  require_install_lock
  rm -f "$WORK_DIR/archive.tar.gz"
  [ -x "$WORK_DIR/lib/kk-cli" ] || fail "暂存程序不完整。"
}
stage_recovery_launcher() {
  cat >"$BOOTSTRAP_DIR/managed-launcher" <<'KK_MANAGED_RECOVERY_LAUNCHER'
#!/usr/bin/env bash
# Per-card launcher and crash recovery for Unix managed upgrades.
set -euo pipefail
umask 077
KK_MANAGED_RECOVERY_LAUNCHER
  declare -f launchd_main_pid valid_selector read_transaction_line >>"$BOOTSTRAP_DIR/managed-launcher"
  cat >>"$BOOTSTRAP_DIR/managed-launcher" <<'KK_MANAGED_RECOVERY_LAUNCHER'

ROOT=${1:-}
SELECTOR=${2:-}
MODE=${3:-start}
case "$ROOT" in /*) ;; *) exit 64 ;; esac
valid_selector "$SELECTOR" && [ "${ROOT##*/}" = "$SELECTOR" ] || exit 64
WORK="$ROOT/.work"
TXN="$WORK/managed-transaction"
RESULT="$WORK/managed-transaction-result"
LIB="$ROOT/lib"
PREVIOUS="$WORK/previous-lib"
STATE_BACKUP="$WORK/rollback-state"
LOCK_PID=
LOCK_DIR=
LOCK_FD=false

private_dir() {
  local path=$1 owner mode
  [ -d "$path" ] && [ ! -L "$path" ] || return 1
  owner=$(stat -c '%u' "$path" 2>/dev/null || stat -f '%u' "$path" 2>/dev/null) || return 1
  [ "$owner" = "$(id -u)" ] || return 1
  mode=$(stat -c '%a' "$path" 2>/dev/null || stat -f '%Lp' "$path" 2>/dev/null) || return 1
  case "$mode" in '' | *[!0-7]*) return 1 ;; esac
  (( (8#$mode & 8#077) == 0 ))
}
private_dir "$ROOT" || exit 77
if [ "$MODE" != start ] || [ -e "$WORK" ] || [ -L "$WORK" ]; then
  private_dir "$WORK" || exit 77
fi

boot_id() {
  case $(uname -s) in
    Linux) tr -d '\n' </proc/sys/kernel/random/boot_id ;;
    Darwin) sysctl -n kern.boottime 2>/dev/null | tr -cd '0-9' ;;
    *) return 1 ;;
  esac
}
# recover-only borrows the installer's helper; never wait on it in release_lock.
INSTALLER_LOCK_PID=${4:-}
recovery_lock_held() {
  if [ "$MODE" = recover-only ]; then
    [[ $INSTALLER_LOCK_PID =~ ^[1-9][0-9]*$ ]] && kill -0 "$INSTALLER_LOCK_PID" 2>/dev/null
  else
    [ "$LOCK_FD" = true ] && kill -0 "$LOCK_PID" 2>/dev/null
  fi
}
write_txn() {
  local phase=$1 tmp="$TXN.tmp.$$"
  # Same-boot candidate acknowledgement runs while the installer owns the lock.
  local borrowed=false
  if [ "$phase" = candidate-started ] && [ "$LOCK_FD" = false ]; then borrowed=true; fi
  [ "$borrowed" = true ] || recovery_lock_held || return 1
  printf '1|%s|%s|%s|%s|%s|%s|%s\n' "$phase" "$target" "$old" "$owner" "$boot" "$opid" "$started" >"$tmp" || return 1
  chmod 0600 "$tmp" || return 1
  [ "$borrowed" = true ] || recovery_lock_held || return 1
  mv -f "$tmp" "$TXN" || return 1
  sync
}
write_result() {
  local online=$1 tmp="$RESULT.tmp.$$"
  recovery_lock_held || return 1
  printf 'failed rollback online=%s target=%s previous=%s operationId=%s\n' "$online" "$target" "$old" "$opid" >"$tmp" || return 1
  chmod 0600 "$tmp" || return 1
  recovery_lock_held || return 1
  mv -f "$tmp" "$RESULT" || return 1
  sync
}
result_is_pending() {
  grep -Fqx "failed rollback online=pending target=$target previous=$old operationId=$opid" "$RESULT" 2>/dev/null
}
live_marker_ready() {
  local version pid generation timestamp extra now actual_pid
  [ -f "$WORK/managed-live" ] && [ ! -L "$WORK/managed-live" ] || return 1
  [ "$(wc -c <"$WORK/managed-live")" -le 256 ] && [ "$(wc -l <"$WORK/managed-live")" -eq 1 ] || return 1
  IFS=' ' read -r version pid generation timestamp extra <"$WORK/managed-live" || return 1
  [ "$version" = "$old" ] && [ -z "${extra:-}" ] || return 1
  case "$pid:$timestamp" in *[!0-9:]* | :* | *:) return 1 ;; esac
  [[ $generation =~ ^[A-Za-z0-9._-]{1,128}$ ]] || return 1
  now=$(date +%s) || return 1
  (( timestamp <= now && now - timestamp <= 10 )) || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  case $(uname -s) in
    Linux)
      actual_pid=$(systemctl --user show "kk-cli-$SELECTOR.service" --property=MainPID --value 2>/dev/null) || return 1
      [ "$actual_pid" = "$pid" ] || return 1 ;;
    Darwin)
      actual_pid=$(launchd_main_pid "gui/$(id -u)/fun.fengwk.kkstudio.kk-cli.$SELECTOR") || return 1
      [ "$actual_pid" = "$pid" ] || return 1 ;;
    *) return 1 ;;
  esac
}
restart_managed_service() {
  case $(uname -s) in
    Linux) systemctl --user restart "kk-cli-$SELECTOR.service" >/dev/null 2>&1 ;;
    Darwin) launchctl kickstart -k "gui/$(id -u)/fun.fengwk.kkstudio.kk-cli.$SELECTOR" >/dev/null 2>&1 ;;
    *) return 1 ;;
  esac
}
candidate_observation_watcher() {
  local target_version=$1 old_version=$2 owner_pid=$3 txn_boot=$4 operation_id=$5 started_at=$6
  local attempt
  for ((attempt = 0; attempt < 600; attempt++)); do
    read_transaction || return 0
    [ "$phase" = candidate-started ] && [ "$target" = "$target_version" ] && [ "$old" = "$old_version" ] &&
      [ "$owner" = "$owner_pid" ] && [ "$boot" = "$txn_boot" ] && [ "$opid" = "$operation_id" ] &&
      [ "$started" = "$started_at" ] || return 0
    if kill -0 "$owner_pid" 2>/dev/null; then sleep 1; continue; fi
    acquire_lock || { sleep 1; continue; }
    if ! read_transaction || [ "$phase" != candidate-started ] || [ "$target" != "$target_version" ] ||
      [ "$old" != "$old_version" ] || [ "$owner" != "$owner_pid" ] || [ "$boot" != "$txn_boot" ] ||
      [ "$opid" != "$operation_id" ] || [ "$started" != "$started_at" ] || kill -0 "$owner_pid" 2>/dev/null; then
      release_lock || true
      return 0
    fi
    # The lock, not candidate READY, proves the installer no longer owns this swap.
    # Restart even if the candidate never became online.
    release_lock || return 1
    if restart_managed_service; then return 0; fi
    sleep 1
  done
}
write_prepared_terminal() {
  local result_tmp="$RESULT.tmp.$$" last="$ROOT/last-operation.json" last_tmp="$ROOT/.last-operation.json.tmp.$$" now json existing_id existing_time
  recovery_lock_held || return 1
  printf 'failed prepared target=%s previous=%s operationId=%s stage=retained\n' "$target" "$old" "$opid" >"$result_tmp" || return 1
  chmod 0600 "$result_tmp" && recovery_lock_held && mv -f "$result_tmp" "$RESULT" || return 1
  if [ -f "$last" ] && [ ! -L "$last" ]; then
    existing_id=$(sed -n 's/.*"operationId":"\([^"]*\)".*/\1/p' "$last")
    existing_time=$(sed -n 's/.*"time":\([0-9][0-9]*\).*/\1/p' "$last")
    if [ "$existing_id" = "$opid" ] || { [[ $existing_time =~ ^[0-9]+$ ]] && (( existing_time > started )); }; then
      write_txn abandoned
      return $?
    fi
  fi
  now=$(( $(date +%s) * 1000 ))
  json=$(printf '{"operationId":"%s","type":"update","targetVersion":"%s","phase":"failed","result":"failed","time":%s,"errorCode":"interrupted-before-publication"}' "$opid" "$target" "$now")
  recovery_lock_held || return 1
  printf '%s\n' "$json" >"$last_tmp" && chmod 0600 "$last_tmp" && recovery_lock_held && mv -f "$last_tmp" "$last" && sync && write_txn abandoned
}
write_terminal_last_operation() {
  local online=$1 phase last="$ROOT/last-operation.json" temp="$ROOT/.last-operation.json.tmp.$$" now json error existing_id existing_time
  if [ -e "$last" ] || [ -L "$last" ]; then
    [ -f "$last" ] && [ ! -L "$last" ] || return 1
    existing_id=$(sed -n 's/.*"operationId":"\([^"]*\)".*/\1/p' "$last")
    existing_time=$(sed -n 's/.*"time":\([0-9][0-9]*\).*/\1/p' "$last")
    case "$existing_time" in '' | *[!0-9]*) return 0 ;; esac
    if [ "$existing_id" != "$opid" ] && (( existing_time > started )); then return 0; fi
    case "$online" in
      true) [ "$existing_id" = "$opid" ] && grep -Fq '"phase":"rollback-online"' "$last" && return 0 ;;
      false) [ "$existing_id" = "$opid" ] && grep -Fq '"phase":"rollback-offline"' "$last" && return 0 ;;
    esac
  fi
  case "$online" in true) phase=rollback-online ;; false) phase=rollback-offline ;; *) return 1 ;; esac
  now=$(( $(date +%s) * 1000 ))
  error=$(printf '"%s"' "$phase")
  json=$(printf '{"operationId":"%s","type":"update","targetVersion":"%s","phase":"%s","result":"failed","time":%s,"errorCode":%s}' \
    "$opid" "$target" "$phase" "$now" "$error")
  [ "${#json}" -le 4096 ] || return 1
  recovery_lock_held || return 1
  printf '%s\n' "$json" >"$temp" && chmod 0600 "$temp" && recovery_lock_held && mv -f "$temp" "$last" && sync
}
publish_terminal_from_result() {
  local online
  case "$(cat "$RESULT" 2>/dev/null || true)" in
    "failed rollback online=true target=$target previous=$old operationId=$opid") online=true ;;
    "failed rollback online=false target=$target previous=$old operationId=$opid") online=false ;;
    *) return 1 ;;
  esac
  write_terminal_last_operation "$online"
}
watch_terminal() {
  local expected_id=$opid expected_start=$started attempts online lock_status status=0
  for ((attempts = 0; attempts <= 120; attempts++)); do
    # Observe without install.lock. Only terminal publication needs to exclude install/update/uninstall.
    if ! result_is_pending; then
      online=
    elif live_marker_ready; then
      online=true
    elif (( attempts == 120 )); then
      online=false
    else
      sleep 1
      continue
    fi
    lock_status=0
    acquire_lock || lock_status=$?
    case "$lock_status" in
      0)
        # .work may have been replaced while observing; never publish for a superseded transaction.
        if read_transaction && [ "$phase" = rolled-back ] && [ "$opid" = "$expected_id" ] && [ "$started" = "$expected_start" ]; then
          if ! result_is_pending; then
            publish_terminal_from_result || status=1
          elif [ -n "$online" ]; then
            { write_result "$online" && write_terminal_last_operation "$online"; } || status=1
          fi
        fi
        release_lock || status=1
        return "$status"
        ;;
      75) ;; # Recheck within the existing observation window if another operation holds the lock.
      *) return 1 ;;
    esac
    if (( attempts < 120 )); then sleep 1; fi
  done
}
start_terminal_watcher() {
  # No shared watcher state: publication is idempotent under install.lock even on repeated starts.
  watch_terminal >/dev/null 2>&1 </dev/null &
}
acquire_lock() {
  local helper="$LIB/kk-cli" attempt code=0 fifo ready
  [ -x "$helper" ] || helper="$PREVIOUS/kk-cli"
  [ -x "$helper" ] || return 1
  # Updaters and uninstallers can remove .work before this helper has acquired install.lock.
  LOCK_DIR=$(mktemp -d "${TMPDIR:-/tmp}/kk-studio-recovery.XXXXXXXX") || return 1
  fifo="$LOCK_DIR/stdin"
  ready="$LOCK_DIR/ready"
  mkfifo -m 0600 "$fifo" || { release_lock; return 1; }
  "$helper" install-lock hold "${ROOT%/*}" <"$fifo" >"$ready" 2>/dev/null &
  LOCK_PID=$!
  exec 9>"$fifo"
  LOCK_FD=true
  for ((attempt = 0; attempt < 100; attempt++)); do
    if grep -qx locked "$ready" 2>/dev/null; then
      rm -rf "$LOCK_DIR" || { release_lock; return 1; }
      LOCK_DIR=
      recovery_lock_held || { release_lock; return 1; }
      return 0
    fi
    if ! kill -0 "$LOCK_PID" 2>/dev/null; then
      wait "$LOCK_PID" || code=$?
      LOCK_PID=
      release_lock
      case "$code" in 75) return 75 ;; *) return 1 ;; esac
    fi
    sleep 0.1
  done
  release_lock
  return 1
}
release_lock() {
  local code=0
  if [ "$LOCK_FD" = true ]; then
    if [ -n "$LOCK_PID" ]; then recovery_lock_held || code=1; fi
    exec 9>&-
    LOCK_FD=false
  fi
  if [ -n "$LOCK_PID" ]; then
    wait "$LOCK_PID" || code=$?
    LOCK_PID=
  fi
  if [ -n "$LOCK_DIR" ]; then
    rm -rf "$LOCK_DIR" || code=1
    LOCK_DIR=
  fi
  return "$code"
}
restore_state() {
  local path name temporary
  for path in "$ROOT"/configuration-*.json; do
    [ -f "$path" ] || [ -L "$path" ] || continue
    name=${path##*/}
    [[ $name =~ ^configuration-[0-9a-f]{64}\.json$ ]] || continue
    recovery_lock_held || return 1
    rm -f "$path" || return 1
  done
  recovery_lock_held || return 1
  rm -f "$ROOT/runtime-invocations.json" || return 1
  if [ -d "$STATE_BACKUP" ]; then
    for path in "$STATE_BACKUP"/*; do
      [ -f "$path" ] && [ ! -L "$path" ] || continue
      name=${path##*/}
      case "$name" in
        runtime-invocations.json) ;;
        configuration-*.json) [[ $name =~ ^configuration-[0-9a-f]{64}\.json$ ]] || continue ;;
        *) continue ;;
      esac
      temporary="$ROOT/.$name.restore.$$"
      recovery_lock_held || return 1
      cp -p "$path" "$temporary" || return 1
      recovery_lock_held || return 1
      mv -f "$temporary" "$ROOT/$name" || return 1
    done
  fi
}
read_transaction() {
  local extra line
  line=$(read_transaction_line "$TXN") || return 1
  IFS='|' read -r schema phase target old owner boot opid started extra <<<"$line" || return 1
  [ "$schema" = 1 ] && [ -z "${extra:-}" ] || return 1
  [[ $phase =~ ^(prepared|swap-started|candidate-pending|candidate-started|rolling-back|rolled-back|committed|abandoned)$ ]] || return 1
  [[ $target =~ ^[0-9A-Za-z._+-]{1,64}$ && $old =~ ^[0-9A-Za-z._+-]{1,64}$ ]] || return 1
  [[ $owner =~ ^[0-9]+$ && $boot =~ ^[A-Za-z0-9-]+$ && $opid =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ && $started =~ ^[0-9]+$ ]] || return 1
}
rollback() {
  local current_version=
  write_txn rolling-back || return 1
  if [ -x "$LIB/kk-cli" ]; then
    current_version=$("$LIB/kk-cli" --version 2>/dev/null || true)
    current_version=${current_version#kk-cli }
  fi
  if [ "$current_version" != "$old" ]; then
    if [ -e "$LIB" ] || [ -L "$LIB" ]; then
      [ ! -e "$WORK/failed-lib" ] && [ ! -L "$WORK/failed-lib" ] || return 1
      recovery_lock_held || return 1
      mv "$LIB" "$WORK/failed-lib" || return 1
    fi
    if [ -e "$PREVIOUS" ] || [ -L "$PREVIOUS" ]; then
      recovery_lock_held || return 1
      mv "$PREVIOUS" "$LIB" || return 1
    else
      [ -x "$LIB/kk-cli" ] || return 1
    fi
  fi
  [ -x "$LIB/kk-cli" ] || return 1
  restore_state || return 1
  write_result pending || return 1
  write_txn rolled-back
}
start_daemon() {
  exec "$LIB/kk-cli" daemon start "$SELECTOR" --runtime-dir "$LIB"
}

if [ "$MODE" = start ] && [ ! -e "$TXN" ] && [ ! -L "$TXN" ]; then
  start_daemon
fi
if [ "$MODE" != start ] && [ "$MODE" != recover-only ] && [ "$MODE" != watch-candidate ]; then exit 64; fi
if [ "$MODE" = watch-candidate ]; then
  [ "$#" -eq 9 ] || exit 64
  shift 3
  candidate_observation_watcher "$@"
  exit $?
fi
if ! read_transaction; then
  [ ! -e "$TXN" ] && [ ! -L "$TXN" ] && [ "$MODE" = start ] || exit 1
  start_daemon
fi
# The installer holds the lock while waiting for the same-boot candidate to start.
if [ "$MODE" = start ] && [ "$phase" != abandoned ] && [ "$phase" != rolled-back ] &&
  { [ "$phase" != candidate-pending ] || [ "$(boot_id)" != "$boot" ]; }; then
  acquire_lock || exit $?
  # The installer may have committed, cleaned up or replaced the transaction.
  if ! read_transaction; then
    [ ! -e "$TXN" ] && [ ! -L "$TXN" ] || { release_lock || true; exit 1; }
    release_lock || exit 1
    start_daemon
  fi
fi
case "$phase" in
  committed)
    recovery_lock_held || { release_lock || true; exit 1; }
    rm -f "$TXN"
    recovery_lock_held || { release_lock || true; exit 1; }
    rm -rf "$PREVIOUS" "$STATE_BACKUP" "$WORK/failed-lib" "$WORK/lib"
    if [ "$MODE" = recover-only ]; then exit 0; fi
    release_lock || exit 1
    start_daemon
    ;;
  prepared)
    write_prepared_terminal || { [ "$MODE" = recover-only ] || release_lock || true; exit 1; }
    if [ "$MODE" = recover-only ]; then exit 0; fi
    release_lock || exit 1
    start_daemon
    ;;
  abandoned)
    if [ "$MODE" = recover-only ]; then exit 0; fi
    release_lock || exit 1
    start_daemon
    ;;
  candidate-pending)
    if [ "$MODE" = start ] && { [ "$LOCK_FD" = false ] || [ "$(boot_id)" = "$boot" ]; }; then
      write_txn candidate-started
      release_lock || exit 1
      nohup "$0" "$ROOT" "$SELECTOR" watch-candidate "$target" "$old" "$owner" "$boot" "$opid" "$started" \
        >/dev/null 2>&1 </dev/null &
      start_daemon
    fi
    ;;
esac
case "$phase" in
  swap-started | candidate-pending | candidate-started | rolling-back)
    rollback || { release_lock || true; exit 1; }
    release_lock || exit 1
    if [ "$MODE" = recover-only ]; then exit 0; fi
    start_terminal_watcher
    start_daemon
    ;;
  rolled-back)
    if [ "$MODE" = recover-only ]; then exit 0; fi
    release_lock || exit 1
    start_terminal_watcher
    start_daemon
    ;;
  *) exit 1 ;;
esac
KK_MANAGED_RECOVERY_LAUNCHER
  chmod 0700 "$BOOTSTRAP_DIR/managed-launcher" || fail "无法保护受管启动恢复器。"
  stage_publish_file "$BOOTSTRAP_DIR/managed-launcher" "$ENV_ROOT" managed-launcher 0700
  STAGED_LAUNCHER=$STAGED_FILE
}
managed_boot_id() {
  if [ "$HOST_OS" = Linux ]; then
    tr -d '\n' </proc/sys/kernel/random/boot_id
  else
    sysctl -n kern.boottime 2>/dev/null | tr -cd '0-9'
  fi
}
write_managed_transaction() {
  local phase=$1 temporary="$WORK_DIR/.managed-transaction.tmp.$$" boot
  if [ -z "$TRANSACTION_STARTED" ]; then TRANSACTION_STARTED=$(( $(date +%s) * 1000 )); fi
  boot=$(managed_boot_id) || fail "无法确定本次启动标识。"
  [ -n "$boot" ] || fail "本次启动标识为空。"
  require_install_lock
  printf '1|%s|%s|%s|%s|%s|%s|%s\n' "$phase" "$VERSION" "$OLD_VERSION" "$$" "$boot" "$OPERATION_ID" "$TRANSACTION_STARTED" >"$temporary" || fail "无法写入升级事务。"
  chmod 0600 "$temporary" || fail "无法保护升级事务。"
  require_install_lock
  mv -f "$temporary" "$WORK_DIR/managed-transaction" || fail "无法发布升级事务。"
  sync || fail "无法持久化升级事务。"
  require_install_lock
}
snapshot_upgrade_state() {
  local path name bytes total=0 count=0
  require_install_lock
  mkdir -m 0700 "$WORK_DIR/rollback-state" || fail "无法创建受管状态快照。"
  for path in "$ENV_ROOT"/configuration-*.json "$ENV_ROOT/runtime-invocations.json"; do
    [ -e "$path" ] || [ -L "$path" ] || continue
    name=${path##*/}
    case "$name" in
      runtime-invocations.json) ;;
      configuration-*.json) [[ $name =~ ^configuration-[0-9a-f]{64}\.json$ ]] || continue ;;
      *) continue ;;
    esac
    check_file "$path" true
    bytes=$(wc -c <"$path")
    (( count < 17 && bytes <= 67108864 )) || fail "受管配置/日志快照超过上限。"
    total=$((total + bytes))
    (( total <= 67108864 )) || fail "受管配置/日志快照超过上限。"
    require_install_lock
    cp -p "$path" "$WORK_DIR/rollback-state/$name" || fail "无法保存旧版受管状态。"
    count=$((count + 1))
  done
}
prepare_upgrade_transaction() {
  local old_output
  old_output=$("$INSTALLED_LIB/kk-cli" --version 2>/dev/null) || fail "无法读取当前程序版本；升级未开始。"
  [[ $old_output =~ ^kk-cli\ ([0-9A-Za-z._+-]{1,64})$ ]] || fail "当前程序版本格式无效；升级未开始。"
  OLD_VERSION=${BASH_REMATCH[1]}
  [ "$OLD_VERSION" != "$VERSION" ] || fail "目标版本与当前版本相同；升级未开始。"
  require_install_lock
  cp -R "$INSTALLED_LIB" "$PREVIOUS_LIB" || fail "无法在停止服务前保存旧程序。"
  require_install_lock
  chmod -R go-rwx "$PREVIOUS_LIB" || fail "无法保护旧程序快照。"
  snapshot_upgrade_state
  write_managed_transaction prepared
}
publish_program() {
  require_install_lock
  if [ -d "$INSTALLED_LIB" ]; then
    if [ "$ACTION" = update ]; then
      mv "$INSTALLED_LIB" "$WORK_DIR/displaced-lib" || fail "无法暂存旧程序目录。"
    else
      mv "$INSTALLED_LIB" "$PREVIOUS_LIB" || fail "无法暂存旧程序目录。"
    fi
  fi
  require_install_lock
  PROGRAM_PUBLISH_ATTEMPTED=true
  mv "$WORK_DIR/lib" "$INSTALLED_LIB" || fail "无法发布新程序目录。"
}
write_transaction_result() {
  local online=$1 operation_id=${2:-$OPERATION_ID} result_target=${3:-$VERSION} temporary="$WORK_DIR/.managed-transaction-result.tmp.$$"
  install_lock_held || return 1
  printf 'failed rollback online=%s target=%s previous=%s operationId=%s\n' "$online" "$result_target" "$OLD_VERSION" "$operation_id" >"$temporary" || return 1
  chmod 0600 "$temporary" && install_lock_held && mv -f "$temporary" "$WORK_DIR/managed-transaction-result" && sync && install_lock_held
}
recover_with_launcher() {
  install_lock_held && [ -x "$INSTALL_LAUNCHER" ] &&
    bash "$INSTALL_LAUNCHER" "$ENV_ROOT" "$SELECTOR" recover-only "$HELPER_PID" && install_lock_held
}
wait_old_version_online() {
  local attempt marker
  for ((attempt = 0; attempt <= UPGRADE_READY_TIMEOUT_SECONDS; attempt++)); do
    install_lock_held || return 1
    marker=$(read_live_marker "$OLD_VERSION") || marker=
    if [ -n "$marker" ]; then return 0; fi
    if (( attempt < UPGRADE_READY_TIMEOUT_SECONDS )); then sleep 1; fi
  done
  return 1
}
rollback_update() {
  local status=0 recovery_status=0 wait_status=0 old_output
  [ "$ACTION" = update ] && [ -f "$WORK_DIR/managed-transaction" ] || return 1
  install_lock_held || return 1
  service_stop_for_rollback || status=1
  install_lock_held || return 1
  "$MGMT_DIR/kk-cli" install-lock wait "$ENV_ROOT" "$VERIFY_TIMEOUT_SECONDS" || wait_status=$?
  if [ "$wait_status" -ne 0 ] || ! install_lock_held; then
    RECOVERY_REQUIRED=true
    return 1
  fi
  recover_with_launcher || recovery_status=1
  install_lock_held || return 1
  if [ -x "$INSTALLED_LIB/kk-cli" ]; then
    old_output=$("$INSTALLED_LIB/kk-cli" --version 2>/dev/null || true)
    [ "$old_output" = "kk-cli $OLD_VERSION" ] || recovery_status=1
  else
    recovery_status=1
  fi
  if [ "$recovery_status" -ne 0 ]; then
    RECOVERY_REQUIRED=true
    PHASE_CODE=rollback
    return 1
  fi
  UPDATE_ROLLED_BACK=true
  ROLLBACK_ONLINE=false
  if [ "$SERVICE_WAS_RUNNING" = true ]; then
    service_start || status=1
    if wait_old_version_online; then ROLLBACK_ONLINE=true; fi
  fi
  if [ "$ROLLBACK_ONLINE" = true ]; then
    write_transaction_result true || status=1
    PHASE_CODE=rollback-online
  else
    write_transaction_result false || status=1
    PHASE_CODE=rollback-offline
  fi
  [ "$status" -eq 0 ]
}
read_live_marker() {
  local expected_version=${1:-$VERSION} marker="$WORK_DIR/managed-live" version pid generation timestamp now actual_pid
  [ -f "$marker" ] && [ ! -L "$marker" ] || return 1
  [ "$(wc -c <"$marker")" -le 256 ] && [ "$(wc -l <"$marker")" -eq 1 ] || return 1
  IFS=' ' read -r version pid generation timestamp extra <"$marker" || return 1
  [ -z "${extra:-}" ] || return 1
  [ "$(file_mode "$marker")" = 600 ] || return 1
  [ "$version" = "$expected_version" ] || return 1
  case "$pid:$timestamp" in *[!0-9:]* | :* | *:) return 1 ;; esac
  [ -n "$generation" ] && [[ $generation =~ ^[A-Za-z0-9._-]{1,128}$ ]] || return 1
  now=$(date +%s) || return 1
  (( timestamp <= now && now - timestamp <= LIVE_MARKER_MAX_AGE_SECONDS )) || return 1
  if [ "$HOST_OS" = Linux ]; then
    actual_pid=$(systemctl --user show "$SERVICE_NAME" --property=MainPID --value 2>/dev/null) || return 1
    [ "$actual_pid" = "$pid" ] || return 1
  else
    actual_pid=$(launchd_main_pid "$LAUNCHD_TARGET") || return 1
    [ "$actual_pid" = "$pid" ] || return 1
  fi
  kill -0 "$pid" 2>/dev/null || return 1
  printf '%s %s %s %s\n' "$version" "$pid" "$generation" "$timestamp"
}
start_and_verify() {
  local attempt stable pid active marker_state= previous_state ready_timeout stable_seconds end_sample proof
  if [ "$ACTION" = update ]; then
    ready_timeout=$UPGRADE_READY_TIMEOUT_SECONDS
    stable_seconds=$UPGRADE_STABLE_SECONDS
  else
    ready_timeout=$VERIFY_TIMEOUT_SECONDS
    stable_seconds=$VERIFY_STABLE_SECONDS
  fi
  stage '7/7 稳定性验证' start
  if [ "$HOST_OS" = Linux ]; then
    systemctl --user daemon-reload >/dev/null 2>&1 || fail "systemd 未能重新加载服务定义。"
    require_install_lock
    systemctl --user enable "$SERVICE_NAME" >/dev/null 2>&1 || fail "systemd 未能启用用户服务。"
    require_install_lock
    systemctl --user reset-failed "$SERVICE_NAME" >/dev/null 2>&1 ||
      fail "无法清除旧 systemd 失败计数；请检查用户服务管理器后重新安装。"
    require_install_lock
    systemctl --user restart "$SERVICE_NAME" >/dev/null 2>&1 || fail "systemd 未能启动服务。"
  else
    launchctl bootstrap "$LAUNCHD_DOMAIN" "$SERVICE_PATH" >/dev/null 2>&1 ||
      fail "launchd 未能加载 LaunchAgent。"
  fi
  PHASE_CODE=verify
  for ((attempt = 0; attempt <= ready_timeout; attempt++)); do
    active=false
    if [ "$HOST_OS" = Linux ]; then
      if systemctl --user is-active --quiet "$SERVICE_NAME"; then active=true; fi
    elif pid=$(launchd_main_pid "$LAUNCHD_TARGET"); then
      if kill -0 "$pid" 2>/dev/null; then active=true; fi
    fi
    if [ "$active" = true ]; then
      if [ "$ACTION" = update ]; then
        marker_state=$(read_live_marker) || marker_state=
        if [ -n "$marker_state" ]; then
          previous_state=${marker_state% *}
          for ((stable = 0; stable < stable_seconds; stable++)); do
            sleep 1
            marker_state=$(read_live_marker) || fail "连接未能在稳定窗口保持 READY，升级事务需要回滚。"
            [ "${marker_state% *}" = "$previous_state" ] || fail "连接代次或进程在稳定窗口内发生变化，升级事务需要回滚。"
          done
          end_sample=$(date +%s) || fail "无法确认升级观察窗口。"
          for ((proof = 0; proof <= LIVE_MARKER_MAX_AGE_SECONDS; proof++)); do
            marker_state=$(read_live_marker) || break
            [ "${marker_state% *}" = "$previous_state" ] || break
            if (( ${marker_state##* } >= end_sample )); then return 0; fi
            sleep 1
          done
          fail "观察窗口结束时未收到同一连接代次的新确认，升级事务需要回滚。"
        fi
      elif [ "$ACTION" != install ] || [ -f "$WORK_DIR/ready" ]; then
        for ((stable = 0; stable < stable_seconds; stable++)); do
          sleep 1
          if [ "$HOST_OS" = Linux ]; then
            systemctl --user is-active --quiet "$SERVICE_NAME" || fail "服务启动失败：服务未能保持运行。"
          else
            [ "$(launchd_main_pid "$LAUNCHD_TARGET")" = "$pid" ] && kill -0 "$pid" 2>/dev/null ||
              fail "服务启动失败：LaunchAgent 未能保持运行。"
          fi
        done
        return 0
      fi
    fi
    if (( attempt < ready_timeout )); then sleep 1; fi
  done
  if [ "$ACTION" = install ] && [ "$active" = true ]; then
    fail "尚未确认连接到 Studio。请检查目标电脑到 Studio 的网络和环境配置。"
  fi
  if [ "$ACTION" = update ]; then
    fail "升级后未在期限内确认精确版本连接到 Studio，或同一进程/连接代次未稳定 60 秒。"
  fi
  fail "服务启动失败：服务启动后没有保持运行。"
}

cmd_install_or_update_arguments() {
  local option value SEEN_OPTIONS= LC_ALL=C studio_shape='^https?://[^/?#@[:space:][:cntrl:]]+/?$'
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
    [ -n "$value" ] || [ "$option" = --studio ] || fail "missing value for $option"
    case "$option" in
      --env) validate_selector "$value" ;;
      --version) VERSION=$value ;;
      --studio) STUDIO=$value ;;
    esac
    shift 2
  done
  [ -n "$SELECTOR" ] && [ -n "$VERSION" ] || fail "$ACTION requires --env and --version"
  validate_version
  if [ "$ACTION" = install ]; then
    [ -n "$BIND_CODE" ] || fail "缺少安装凭据。请在 Studio 中复制完整的安装命令后重新运行。"
    if [[ $BIND_CODE == *[[:cntrl:]]* ]] || [ "${#BIND_CODE}" -gt 4096 ]; then
      fail "安装凭据格式无效。请在 Studio 中复制完整的安装命令后重新运行。"
    fi
    [[ $STUDIO =~ $studio_shape ]] || fail "--studio 必须是 Studio 的地址，例如 https://studio.example.com。"
  fi
}
cmd_uninstall_arguments() {
  local option
  while [ $# -gt 0 ]; do
    option=$1
    case "$option" in
      --env)
        [ -z "$SELECTOR" ] || fail "duplicate option: --env"
        [ $# -ge 2 ] || fail "missing value for --env"
        validate_selector "$2"
        shift 2 ;;
      --delete-card-data)
        [ "$DELETE_CARD_DATA" = false ] || fail "duplicate option: --delete-card-data"
        DELETE_CARD_DATA=true
        shift ;;
      *) fail "unknown option (value not echoed)" ;;
    esac
  done
  [ -n "$SELECTOR" ] || fail "uninstall requires --env <deploymentUUID>.<environmentId>"
}
recover_pending_transaction() {
  local transaction="$WORK_DIR/managed-transaction" schema txn_phase txn_target owner boot txn_operation_id txn_started marker attempt txn_online=false pending_result
  [ -e "$transaction" ] || [ -L "$transaction" ] || return 0
  local line
  line=$(read_transaction_line "$transaction") || fail "受管升级事务记录无效；为保护当前程序，拒绝继续。"
  IFS='|' read -r schema txn_phase txn_target OLD_VERSION owner boot txn_operation_id txn_started <<<"$line" ||
    fail "无法读取受管升级事务；为保护当前程序，拒绝继续。"
  [ "$schema" = 1 ] && [[ $txn_target =~ $VERSION_PATTERN && $OLD_VERSION =~ $VERSION_PATTERN && $txn_operation_id =~ $UUID_PATTERN && $txn_started =~ ^[0-9]+$ ]] ||
    fail "受管升级事务字段无效；为保护当前程序，拒绝继续。"
  pending_result="failed rollback online=pending target=$txn_target previous=$OLD_VERSION operationId=$txn_operation_id"
  case "$txn_phase" in
    prepared)
      recover_with_launcher || fail "无法记录未发布升级事务的中断结果。"
      PRESERVE_OPERATION_RECORD=true
      PHASE_CODE=interrupted-before-publication
      fail "检测到此前升级在发布前中断；已保留暂存版本供后续处理。" ;;
    abandoned)
      recover_with_launcher || fail "无法确认已终止的升级事务。"
      ;;
    committed)
      recover_with_launcher || fail "无法完成已提交升级的暂存清理。"
      ;;
    rolled-back)
      if grep -Fqx "$pending_result" "$WORK_DIR/managed-transaction-result" 2>/dev/null; then
        for ((attempt = 0; attempt <= UPGRADE_READY_TIMEOUT_SECONDS; attempt++)); do
          marker=$(read_live_marker "$OLD_VERSION") || marker=
          if [ -n "$marker" ]; then txn_online=true; break; fi
          if ! grep -Fqx "$pending_result" "$WORK_DIR/managed-transaction-result" 2>/dev/null; then
            grep -Fqx "failed rollback online=true target=$txn_target previous=$OLD_VERSION operationId=$txn_operation_id" "$WORK_DIR/managed-transaction-result" 2>/dev/null && txn_online=true
            break
          fi
          if (( attempt < UPGRADE_READY_TIMEOUT_SECONDS )); then sleep 1; fi
        done
        write_transaction_result "$txn_online" "$txn_operation_id" "$txn_target" || fail "无法发布中断事务终态。"
        write_transaction_last_operation "$txn_operation_id" "$txn_target" "$txn_online" || fail "无法发布中断事务诊断。"
        if [ "$txn_online" != true ]; then
          PHASE_CODE=rollback-offline
          PRESERVE_OPERATION_RECORD=true
          fail "旧程序已恢复，但未确认重新连接 Studio；升级未继续。"
        fi
        UPDATE_ROLLED_BACK=true
        ROLLBACK_ONLINE=true
      fi
      ;;
    swap-started | candidate-pending | candidate-started | rolling-back)
      # A failed takeover is not a terminal result for the interrupted operation.
      PRESERVE_OPERATION_RECORD=true
      stop_service_and_wait '恢复中断的升级事务'
      PHASE_CODE=rollback
      recover_with_launcher || fail "无法恢复中断的升级事务；原事务已保留。"
      PRESERVE_OPERATION_RECORD=false
      UPDATE_ROLLED_BACK=true
      ROLLBACK_ONLINE=false
      if [ "$SERVICE_WAS_RUNNING" = true ]; then
        service_start || fail "旧程序已恢复，但服务启动失败。"
        if wait_old_version_online; then txn_online=true; fi
      fi
      if [ "$txn_online" = true ]; then ROLLBACK_ONLINE=true; fi
      write_transaction_result "$txn_online" "$txn_operation_id" "$txn_target" || fail "旧程序已恢复，但无法发布事务终态记录。"
      write_transaction_last_operation "$txn_operation_id" "$txn_target" "$txn_online" ||
        fail "已恢复旧程序，但无法发布中断事务终态诊断。"
      ;;
    *) fail "受管升级事务阶段无效；为保护当前程序，拒绝继续。" ;;
  esac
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
  ensure_private_root "$INSTALL_ROOT"
  ensure_private_root "$ENVS_ROOT"
  hold_install_lock '5/7 取得操作锁'
  require_ownership
  ensure_private_root "$INSTALL_ROOT"
  ensure_private_root "$ENVS_ROOT"
  ensure_private_root "$ENV_ROOT"
  check_managed_paths
  check_existing_program
  require_install_lock
  recover_pending_transaction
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
  stage_recovery_launcher
  stage_publish_file "$BOOTSTRAP_DIR/service" "${SERVICE_PATH%/*}" service 0644
  staged_service=$STAGED_FILE
  if [ "$operation" = update ]; then
    prepare_upgrade_transaction
  fi
  require_install_lock
  stop_service_and_wait '6/7 停止发布启动'
  if [ "$operation" = update ]; then
    rm -rf "$WORK_DIR/rollback-state" || fail "无法刷新已停止 Daemon 的事务快照。"
    snapshot_upgrade_state
  fi
  if [ "$operation" = install ] && [ "$existing_card" = true ]; then
    run_daemon_bind
  fi
  PHASE_CODE=validate
  run_daemon_check "$STAGED_BINARY"
  require_install_lock
  if [ "$operation" = install ]; then
    : > "$WORK_DIR/awaiting-ready" || fail "无法准备本次安装的连接确认。"
  fi
  PHASE_CODE=publish
  mv -f "$STAGED_LAUNCHER" "$INSTALL_LAUNCHER" || fail "无法发布受管启动恢复器。"
  require_install_lock
  mv -f "$staged_service" "$SERVICE_PATH" || fail "无法发布受管服务定义。"
  if [ "$operation" = update ]; then
    write_managed_transaction swap-started
  fi
  publish_program
  if [ "$operation" = update ]; then
    write_managed_transaction candidate-pending
  fi
  if [ "$HOST_OS" = Darwin ]; then
    : >>"$STDOUT_LOG"
    : >>"$STDERR_LOG"
    chmod 0600 "$STDOUT_LOG" "$STDERR_LOG"
  fi
  require_install_lock
  start_and_verify
  require_install_lock
  if [ "$operation" = update ]; then
    write_managed_transaction committed
  fi
  PHASE_CODE=done
  if [ "$operation" = install ]; then
    SUCCESS_OUTPUT="安装完成，环境已连接到 Studio。"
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
remove_skills() {
  # 不带尾部斜杠：skills 本身或其中的符号链接只删除链接，不进入目标。
  rm -rf "$ENV_ROOT/skills" || fail "无法删除技能目录：$ENV_ROOT/skills"
}
remove_card_data() {
  # 操作锁位于外层 environments/install.lock，可安全移除整个卡片目录，不留壳文件。
  rm -rf "$ENV_ROOT" || fail "无法删除卡片目录：$ENV_ROOT"
  CARD_DELETED=true
}
refuse_unrestored_uninstall() {
  if needs_program_restore; then
    RECOVERY_REQUIRED=true
    fail "找不到当前安装程序；请先恢复程序再卸载。"
  fi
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
  refuse_unrestored_uninstall
  # 只有配置/数据而没有服务定义或程序时无事可做；服务已被移除但 lib 仍残留时仍要完成清理。
  if [ "$has_service" = false ] && [ ! -d "$INSTALLED_LIB" ]; then
    if [ "$DELETE_CARD_DATA" = true ]; then
      fail "无法取得卡片操作锁；受管程序不存在，未删除任何卡片数据。"
    fi
    if [ -e "$ENV_ROOT/skills" ] || [ -L "$ENV_ROOT/skills" ]; then
      fail "无法取得卡片操作锁；受管程序不存在，未删除技能目录：$ENV_ROOT/skills"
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
  refuse_unrestored_uninstall
  stop_service_and_wait '3/3 停止并移除服务'
  if [ "$HOST_OS" = Linux ] && [ -f "$SERVICE_PATH" ]; then
    # Keep the verified definition in place until systemd removes its enable links.
    PHASE_CODE=disable
    systemctl --user disable "$SERVICE_NAME" >/dev/null 2>&1 ||
      fail "systemd 未能禁用用户服务，未删除受管服务定义或程序。"
  fi
  PHASE_CODE=publish
  require_install_lock
  rm -rf "$WORK_DIR" || fail "无法清理受管暂存。"
  # 先于服务定义和程序删除，失败后仍可取得操作锁重试。
  require_install_lock
  remove_skills
  require_install_lock
  rm -f "$SERVICE_PATH" || fail "无法移除受管服务定义。"
  require_install_lock
  rm -rf "$INSTALLED_LIB" || fail "无法移除受管程序目录。"
  require_install_lock
  if [ "$DELETE_CARD_DATA" = true ]; then remove_card_data; fi
  if [ "$HOST_OS" = Linux ]; then systemctl --user daemon-reload >/dev/null 2>&1 || true; fi
  PHASE_CODE=done
  if [ "$DELETE_CARD_DATA" = true ]; then
    SUCCESS_OUTPUT="KK Studio 环境已卸载，受管服务、程序与卡片目录已彻底移除。"
  else
    SUCCESS_OUTPUT="KK Studio 环境已卸载，受管服务、程序和技能已移除。

配置、凭据与用户数据已保留。"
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
    [ "${#value}" -le 4 ] && [ "$value" -le 3600 ] || fail "verification windows exceed the supported limit"
  done
  VERIFY_TIMEOUT_SECONDS=$((10#$VERIFY_TIMEOUT_SECONDS))
  VERIFY_STABLE_SECONDS=$((10#$VERIFY_STABLE_SECONDS))
  case "$action" in
    install | update)
      ACTION=$action
      cmd_install_or_update_arguments "$@" ;;
    status)
      [ $# -eq 2 ] && [ "$1" = --env ] || fail "$action requires exactly --env <deploymentUUID>.<environmentId>"
      validate_selector "$2"
      ACTION=status ;;
    uninstall)
      ACTION=uninstall
      cmd_uninstall_arguments "$@" ;;
  esac
  INSTALL_ROOT="$HOME/.kk-studio"
  ENVS_ROOT="$INSTALL_ROOT/environments"
  ENV_ROOT="$ENVS_ROOT/$SELECTOR"
  INSTALLED_LIB="$ENV_ROOT/lib"
  WORK_DIR="$ENV_ROOT/.work"
  PREVIOUS_LIB="$WORK_DIR/previous-lib"
  INSTALL_LAUNCHER="$ENV_ROOT/managed-launcher.sh"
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
  case "$HOST_OS" in
    Linux)
      SERVICE_NAME="$SERVICE_PREFIX-$SELECTOR.service"
      SERVICE_PATH="$HOME/.config/systemd/user/$SERVICE_NAME"
      SERVICE_MARKER=$UNIT_MARKER ;;
    Darwin)
      LAUNCHD_LABEL="$LAUNCHD_PREFIX.$SELECTOR"
      LAUNCHD_DOMAIN="gui/$(id -u)"
      LAUNCHD_TARGET="$LAUNCHD_DOMAIN/$LAUNCHD_LABEL"
      SERVICE_PATH="$HOME/Library/LaunchAgents/$LAUNCHD_LABEL.plist"
      SERVICE_MARKER=$PLIST_MARKER ;;
  esac
  case "$ACTION" in
    install | update)
      cmd_install_or_update "$ACTION" ;;
    status) cmd_status ;;
    uninstall)
      cmd_uninstall ;;
  esac
}
main "$@"
