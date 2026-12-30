#!/usr/bin/env bash
#
# 把目标库替换成一个「完全空、但元数据与原来一致」的新库。
#
# 不依赖导出包、不管理任何服务的生命周期：
#
#   1. 只读预检：目标库存在、不是模板、允许连接、没有其他活动会话，且当前角色确实有需要的权限；
#   2. 写一份完整的 custom-format 备份到仓库外（owner-only），并用 pg_restore --list 验证；
#   3. 把旧库改名为带时间戳的快照库并禁止连接（不删除、也不 kill 任何会话）；
#   4. 用原 owner/encoding/locale provider/tablespace/connection limit 建一个空库；
#   5. 切换前失败时尝试恢复原库；切换后失败时报告现状，不回滚已完成的切换。
#
# 建库阶段先在临时名下把库建完（含连接数限制），最后才改名成目标库名：目标库名要么不存在，
# 要么已经是一个完整可用的空库，不会短暂暴露一个还没套用连接数限制的新库。
#
# 之后由外部 schema/Flyway 初始化在空库上执行基线迁移：本脚本不启动、不检查、也不管理任何服务的
# 生命周期。数据库访问全部走原生 libpq 客户端与继承的连接设置，脚本不会提示输入口令。
#
# --cleanup-snapshots 是独立的验收后清理模式：显式确认后删除目标库的冻结快照，不执行 reset。
#
# 连接来源按优先级合并：--host/--port/--username/--database > VPS_POSTGRES_* > 标准 libpq。

set -euo pipefail
umask 077

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
# shellcheck disable=SC1091 # dynamic path resolves next to this entrypoint
. "$SCRIPT_DIR/lib/database-maintenance.sh"

WORK_DIR=${KK_STUDIO_RESET_DIR:-"$DEFAULT_MAINTENANCE_DIR/backup"}
DRY_RUN=false
ASSUME_YES=false
CLEANUP_SNAPSHOTS=false
CLEANUP_STARTED=false
CLEANUP_DROPPED=0
STAMP=$(date -u +%Y%m%dT%H%M%SZ)

TARGET_DB=
SNAPSHOT_DB=
PARTIAL_DB=
BACKUP_FILE=
CHECKSUM_FILE=
BACKUP_STAGE_DIR=
CLI_HOST=
CLI_PORT=
CLI_USERNAME=
CLI_DATABASE=

# DDL 可能已提交但客户端未收到回执；失败时以库身份判断进度。
ORIGINAL_OID=
PARTIAL_OID=
RENAME_STARTED=false
RENAMED=false
CREATED_DB=
TARGET_REPLACED=false

DB_OWNER=
DB_ENCODING=
DB_LOCALE_PROVIDER=
DB_COLLATE=
DB_CTYPE=
DB_LOCALE=
DB_ICU_RULES=
DB_TABLESPACE=
DB_CONNECTION_LIMIT=
DB_SIZE_BYTES=
PRIVILEGE_MODE=

usage() {
  cat <<'EOF'
Usage: scripts/ops/reset-database.sh [options]

Back up, freeze and replace the target database with a completely empty database that keeps
its owner, encoding, locale provider/settings, tablespace and connection limit.  The current
schema is then applied by the external schema/Flyway initialization, not by this script.

Options:
  --cleanup-snapshots
                   delete this target's frozen *_pre_<UTCstamp> databases instead of resetting
  --work-dir PATH  owner-only backup directory (default: ${XDG_STATE_HOME:-~/.local/state}/kk-studio/maintenance/backup)
  --yes            skip the interactive database-name confirmation
  --dry-run        read-only preflight and plan; writes nothing and changes nothing
  -h, --help       Show this help

Connection (no password is ever taken from the command line):
  --host HOST      database host to connect to
  --port PORT      database port, 1-65535
  --username USER  role to connect as
  --database NAME  plain target database name; the database libpq connects to when omitted

  A flag wins over the matching VPS_POSTGRES_HOST, VPS_POSTGRES_PORT, VPS_POSTGRES_USERNAME or
  VPS_POSTGRES_DATABASE variable. Any of these four flags or nonempty overrides disables
  PGSERVICE entirely, even --database alone. Missing fields then use direct libpq defaults.
  To use a service, omit all four flags and overrides. Verify the actual host, port, user and
  database before proceeding; a database name alone cannot identify the server.
  A password override alone preserves PGSERVICE. Use VPS_POSTGRES_PASSWORD, PGPASSWORD or PGPASSFILE:
  psql/pg_dump/pg_restore/createdb always run with --no-password, so a missing credential fails
  instead of prompting.

  The resolved PGHOST, PGHOSTADDR and PGPORT must not contain commas. When using PGSERVICE,
  the service entry must name a single host; this script does not check the service file.

Reset refused before any change:
  other sessions still connected to the target (nothing is killed), a template database,
  a database that does not allow connections, a target equal to the maintenance database,
  a custom database ACL or role setting, an existing snapshot name, and a role that cannot
  rename the target (the database owner or a superuser is required), cannot create a database
  (CREATEDB) or cannot hand the new database to the original owner.

Workflow:
  1. In the product, configure the connection and the agents, then export the settings with
     the product's settings sync.
  2. Stop application writes for the whole reset. Run only one maintenance operation per target.
  3. Run this script to back up the target and replace it with an empty database.
  4. Apply the current schema with the external schema/Flyway initialization.
  5. Start the product and sync the settings back in.

  Providers that forbid renaming or creating a database (some managed services) cannot run this
  script; use whatever lifecycle feature the provider offers, then apply the current schema and
  sync the settings back in.

Snapshot cleanup (only after import and recovery have been verified):
  --cleanup-snapshots --dry-run lists this target's frozen snapshots without changing anything.
  --cleanup-snapshots deletes that list after confirmation; --yes skips confirmation.
  Only exact <target>_pre_YYYYMMDDTHHMMSSZ names with connections disabled are eligible.
  Templates, the target and maintenance database are excluded. No age or newest-snapshot exemption.
  Cleanup never runs as part of reset and does not touch backup files or object storage.
  It needs psql and snapshot ownership (or superuser), not CREATEDB or backup tools.
  The target may remain online. Do not concurrently reset, rename, unfreeze or replace snapshots.
  No sessions are killed. A failed deletion stops the operation; earlier deletions cannot roll back.

Environment:
  VPS_POSTGRES_HOST, VPS_POSTGRES_PORT, VPS_POSTGRES_USERNAME, VPS_POSTGRES_PASSWORD,
  VPS_POSTGRES_DATABASE         connection overrides (see above)
  KK_STUDIO_RESET_DIR           default: $KK_STUDIO_MAINTENANCE_DIR/backup
  KK_STUDIO_MAINTENANCE_DIR     default: ${XDG_STATE_HOME:-$HOME/.local/state}/kk-studio/maintenance
  KK_STUDIO_MAINTENANCE_DB      default: postgres
  KK_STUDIO_REPO_ROOT           repository root override
EOF
}

configure_paths() {
  SNAPSHOT_DB="${TARGET_DB}_pre_${STAMP}"
  PARTIAL_DB=$(partial_database_name)
  BACKUP_FILE="$WORK_DIR/${TARGET_DB}_${STAMP}.dump"
  CHECKSUM_FILE="$WORK_DIR/${TARGET_DB}_${STAMP}.dump.sha256"
}

# 新库先在带时间戳的临时名下建完，再改名为目标库名；临时名不超过 63 字节。
partial_database_name() {
  local suffix="__kk_partial_${STAMP}"
  printf '%s%s\n' "${TARGET_DB:0:$((63 - ${#suffix}))}" "$suffix"
}

require_maintenance_database() {
  require_identifier "$MAINTENANCE_DB" "KK_STUDIO_MAINTENANCE_DB"
  [ "$MAINTENANCE_DB" != "$TARGET_DB" ] \
    || fail "the target database must differ from the maintenance database: $MAINTENANCE_DB"
}

# 固定预览时的 OID 和名称；同名替换或状态变化必须停止，不能把新到的快照加入已确认范围。
require_cleanup_candidate() {
  local oid=$1
  local name=$2
  local state
  state=$(database_scalar "$MAINTENANCE_DB" \
    "select case
       when datallowconn or datistemplate then 'not a frozen non-template database'
       when not (datdba = (select oid from pg_roles where rolname = current_user)
         or (select rolsuper from pg_roles where rolname = current_user)) then 'not the database owner or a superuser'
       when exists (select 1 from pg_stat_activity where datid = d.oid) then 'active sessions exist'
       else 'ready' end
     from pg_database d where oid = '$oid'::oid and datname = '$name'
       and datname not in ('$TARGET_DB', '$MAINTENANCE_DB')")
  [ "$state" = ready ] \
    || fail "cannot delete snapshot $name: ${state:-database identity changed or disappeared}"
}

cleanup_snapshots() {
  require_maintenance_database
  local candidates
  candidates=$(database_scalar "$MAINTENANCE_DB" \
    "select oid || '|' || datname from pg_database
     where datname ~ '^${TARGET_DB}_pre_[0-9]{8}T[0-9]{6}Z$'
       and not datallowconn and not datistemplate
       and datname not in ('$TARGET_DB', '$MAINTENANCE_DB')
     order by datname")

  echo
  echo "Snapshot cleanup:"
  echo "  database:       $TARGET_DB"
  echo "  maintenance db: $MAINTENANCE_DB"
  if [ -z "$candidates" ]; then
    echo "No frozen snapshots matched; nothing was changed."
    return
  fi

  local oid name size count=0
  # 先检查整个列表，避免第二个库的权限或会话问题在第一个库已删除后才被发现。
  while IFS='|' read -r oid name; do
    require_cleanup_candidate "$oid" "$name"
  done <<< "$candidates"
  while IFS='|' read -r oid name; do
    size=$(database_scalar "$MAINTENANCE_DB" "select pg_database_size('$oid'::oid)")
    echo "  snapshot:       $name ($size bytes)"
    count=$((count + 1))
  done <<< "$candidates"
  echo "  snapshots:      $count"
  echo
  echo "All listed snapshots, including the newest, will be permanently deleted."
  echo "Verify the configuration import and usable full backups before continuing."
  echo "The target database, backup files and object storage are not changed."

  if [ "$DRY_RUN" = true ]; then
    echo "Dry-run complete: nothing was written and no snapshots were deleted."
    return
  fi
  if [ "$ASSUME_YES" != true ]; then
    local confirmation
    if ! read -r -p "Type the target database name to delete these snapshots: " confirmation; then
      fail "confirmation input was not available"
    fi
    [ "$confirmation" = "$TARGET_DB" ] || fail "confirmation did not match the database name"
  fi

  CLEANUP_STARTED=true
  # 确认可能耗时：整批复查后仍在每次 DROP 前检查；DROP 本身拒绝活动连接，不使用 FORCE。
  while IFS='|' read -r oid name; do
    require_cleanup_candidate "$oid" "$name"
  done <<< "$candidates"
  while IFS='|' read -r oid name; do
    require_cleanup_candidate "$oid" "$name"
    psql_database "$MAINTENANCE_DB" -c "drop database \"$name\"" > /dev/null
    CLEANUP_DROPPED=$((CLEANUP_DROPPED + 1))
    echo "Deleted snapshot: $name"
  done <<< "$candidates"
  echo "Snapshot cleanup complete: $CLEANUP_DROPPED snapshot(s) deleted."
}

preflight() {
  require_command node
  require_command psql
  require_command pg_dump
  require_command pg_restore
  require_command createdb
  require_maintenance_database
  [ ${#SNAPSHOT_DB} -le 63 ] || fail "the snapshot database name exceeds 63 bytes"
  require_external_directory "$WORK_DIR" "the backup directory"

  local connected
  connected=$(database_scalar "$TARGET_DB" "select current_database()")
  [ "$connected" = "$TARGET_DB" ] || fail "connected to an unexpected database"

  ORIGINAL_OID=$(database_scalar "$MAINTENANCE_DB" \
    "select oid from pg_database where datname = '$TARGET_DB'")
  [[ $ORIGINAL_OID =~ ^[1-9][0-9]*$ ]] || fail "the target database does not exist"

  local is_template
  is_template=$(database_scalar "$MAINTENANCE_DB" \
    "select datistemplate from pg_database where datname = '$TARGET_DB'")
  [ "$is_template" = f ] || fail "the target database must not be a template"

  local allows_connections
  allows_connections=$(database_scalar "$MAINTENANCE_DB" \
    "select datallowconn from pg_database where datname = '$TARGET_DB'")
  [ "$allows_connections" = t ] || fail "the target database is frozen (allow_connections false)"

  local sessions
  sessions=$(database_scalar "$MAINTENANCE_DB" \
    "select count(*) from pg_stat_activity
      where datname = '$TARGET_DB' and pid <> pg_backend_pid()")
  [ "$sessions" = 0 ] \
    || fail "refusing to reset: $sessions other session(s) are still connected to the target; stop application writes for the whole reset and retry. This check does not stop them"

  local custom_acl
  custom_acl=$(database_scalar "$MAINTENANCE_DB" \
    "select coalesce(cardinality(datacl), 0) from pg_database where datname = '$TARGET_DB'")
  [ "$custom_acl" = 0 ] \
    || fail "the target carries a custom database ACL that this script does not recreate; grant it again after the reset"

  local role_settings
  role_settings=$(database_scalar "$MAINTENANCE_DB" \
    "select count(*) from pg_db_role_setting
      where setdatabase = (select oid from pg_database where datname = '$TARGET_DB')")
  [ "$role_settings" = 0 ] \
    || fail "the target carries custom database role settings that this script does not recreate; set them again after the reset"

  local snapshot_exists
  snapshot_exists=$(database_scalar "$MAINTENANCE_DB" \
    "select count(*) from pg_database where datname = '$SNAPSHOT_DB'")
  [ "$snapshot_exists" = 0 ] || fail "the snapshot database already exists: $SNAPSHOT_DB"

  local partial_exists
  partial_exists=$(database_scalar "$MAINTENANCE_DB" \
    "select count(*) from pg_database where datname = '$PARTIAL_DB'")
  [ "$partial_exists" = 0 ] \
    || fail "a database left behind by an earlier failed run still exists: $PARTIAL_DB; drop it before retrying"

  capture_database_metadata
  require_privileges
}

# 一次往返读一个字段。owner/locale/tablespace 名可以包含任意字符（包括 '|'），把多个字段拼成一行
# 再用分隔符切分会把它们读错，因此这里逐字段读取。
capture_database_metadata() {
  DB_OWNER=$(database_scalar "$MAINTENANCE_DB" \
    "select pg_get_userbyid(datdba) from pg_database where datname = '$TARGET_DB'")
  DB_ENCODING=$(database_scalar "$MAINTENANCE_DB" \
    "select pg_encoding_to_char(encoding) from pg_database where datname = '$TARGET_DB'")
  DB_COLLATE=$(database_scalar "$MAINTENANCE_DB" \
    "select datcollate from pg_database where datname = '$TARGET_DB'")
  DB_CTYPE=$(database_scalar "$MAINTENANCE_DB" \
    "select datctype from pg_database where datname = '$TARGET_DB'")
  DB_LOCALE=$(database_scalar "$MAINTENANCE_DB" \
    "select coalesce(to_jsonb(d)->>'datlocale', '') from pg_database d where d.datname = '$TARGET_DB'")
  DB_ICU_RULES=$(database_scalar "$MAINTENANCE_DB" \
    "select coalesce(to_jsonb(d)->>'daticurules', '') from pg_database d where d.datname = '$TARGET_DB'")
  DB_TABLESPACE=$(database_scalar "$MAINTENANCE_DB" \
    "select coalesce((select t.spcname from pg_tablespace t where t.oid = d.dattablespace), '')
       from pg_database d where d.datname = '$TARGET_DB'")
  DB_CONNECTION_LIMIT=$(database_scalar "$MAINTENANCE_DB" \
    "select datconnlimit from pg_database where datname = '$TARGET_DB'")
  DB_SIZE_BYTES=$(database_scalar "$MAINTENANCE_DB" \
    "select pg_database_size(datname) from pg_database where datname = '$TARGET_DB'")
  # ICU 的 datlocale 与规则用 to_jsonb 读取，避免绑定到某个服务器版本。
  local provider_code
  provider_code=$(database_scalar "$MAINTENANCE_DB" \
    "select coalesce(to_jsonb(d)->>'datlocprovider', 'c') from pg_database d where d.datname = '$TARGET_DB'")

  [ -n "$DB_OWNER" ] || fail "cannot read the owner of the target database"
  [ -n "$DB_ENCODING" ] || fail "cannot read the encoding of the target database"
  [ -n "$DB_COLLATE" ] || fail "cannot read the collation of the target database"
  [ -n "$DB_CTYPE" ] || fail "cannot read the character type of the target database"
  [ -n "$DB_TABLESPACE" ] || fail "cannot read the tablespace of the target database"
  case "$DB_SIZE_BYTES" in
    '' | *[!0-9]*) fail "cannot read the size of the target database" ;;
  esac
  case "$DB_CONNECTION_LIMIT" in
    '' | *[!0-9-]*) fail "cannot read the connection limit of the target database" ;;
  esac
  case "$provider_code" in
    c) DB_LOCALE_PROVIDER=libc ;;
    i) DB_LOCALE_PROVIDER=icu ;;
    b) DB_LOCALE_PROVIDER=builtin ;;
    *) fail "unsupported database locale provider" ;;
  esac
  if [ "$DB_LOCALE_PROVIDER" = icu ] && [ -z "$DB_LOCALE" ]; then
    # PostgreSQL 15 kept the ICU locale in datcollate and has no datlocale column.
    DB_LOCALE=$DB_COLLATE
  fi
  if [ "$DB_LOCALE_PROVIDER" = icu ] && [ -z "$DB_LOCALE" ]; then
    fail "cannot read the ICU locale of the target database"
  fi
}

# 自管数据库的常见形态是「一个非超级用户的 owner 角色」：reset 需要的只是能改目标库、能建库、能把
# 新库交给原 owner，以及 pg_dump 能读全部业务表（这一步由备份本身在任何变更之前验证）。缺少哪一项
# 就只读失败，不动数据库。
require_privileges() {
  local is_superuser
  local can_createdb
  local owns_target
  local can_own_target
  is_superuser=$(database_scalar "$MAINTENANCE_DB" \
    "select rolsuper from pg_roles where rolname = current_user")
  can_createdb=$(database_scalar "$MAINTENANCE_DB" \
    "select rolcreatedb from pg_roles where rolname = current_user")
  owns_target=$(database_scalar "$MAINTENANCE_DB" \
    "select datdba = (select oid from pg_roles where rolname = current_user)
       from pg_database where datname = '$TARGET_DB'")
  can_own_target=$(database_scalar "$MAINTENANCE_DB" \
    "select pg_has_role(current_user, $(sql_literal "$DB_OWNER"), 'SET')")

  if [ "$is_superuser" = t ]; then
    PRIVILEGE_MODE="superuser"
    return
  fi
  [ "$owns_target" = t ] \
    || fail "the connected role cannot rename or freeze $TARGET_DB; connect as the database owner ($DB_OWNER) or as a superuser"
  [ "$can_createdb" = t ] \
    || fail "the connected role cannot create databases; grant CREATEDB to it or connect as a superuser"
  [ "$can_own_target" = t ] \
    || fail "the connected role cannot create a database owned by $DB_OWNER; grant it membership of that role or connect as a superuser"
  PRIVILEGE_MODE="database owner with CREATEDB"
}

show_plan() {
  echo
  echo "Reset:"
  echo "  database:       $TARGET_DB"
  echo "  maintenance db: $MAINTENANCE_DB"
  echo "  role:           $PRIVILEGE_MODE"
  echo "  owner:          $DB_OWNER"
  echo "  encoding:       $DB_ENCODING"
  echo "  locale:         $DB_LOCALE_PROVIDER ${DB_LOCALE:-$DB_COLLATE}"
  echo "  tablespace:     $DB_TABLESPACE"
  echo "  connect limit:  $DB_CONNECTION_LIMIT"
  echo "  database size:  $DB_SIZE_BYTES bytes"
  echo "  backup:         $BACKUP_FILE"
  echo "  snapshot:       $SNAPSHOT_DB (frozen with allow_connections=false)"
  echo
  echo "Plan:"
  echo "  1. Write and validate a custom-format pg_dump. It is a consistent point in time,"
  echo "     not a fence against writes that commit before the database is frozen."
  echo "  2. Rename the target to $SNAPSHOT_DB and disable connections to it."
  echo "  3. Create the empty database as $PARTIAL_DB, apply the metadata, then rename it"
  echo "     to $TARGET_DB. Before the switch, attempt recovery only after verifying database"
  echo "     identities. If identities are uncertain, stop for manual inspection."
  echo "  4. Apply the current schema with the external schema/Flyway initialization, then start"
  echo "     the product and sync the settings back in."
}

confirm_operation() {
  if [ "$ASSUME_YES" = true ]; then
    return
  fi
  echo
  echo "Everything in $TARGET_DB is removed and replaced by an empty database that keeps its metadata."
  echo "Export the product settings before continuing; only the full backup and the frozen snapshot"
  echo "keep the current data."
  local confirmation
  if ! read -r -p "Type the database name to continue: " confirmation; then
    fail "confirmation input was not available"
  fi
  [ "$confirmation" = "$TARGET_DB" ] || fail "confirmation did not match the database name"
}

prepare_work_directory() {
  prepare_owner_only_directory "$WORK_DIR"
  local path
  for path in "$BACKUP_FILE" "$CHECKSUM_FILE"; do
    [ ! -e "$path" ] && [ ! -L "$path" ] \
      || fail "refusing to overwrite an existing artifact: $path"
  done

  local available_kib
  local required_kib
  available_kib=$(df -Pk "$WORK_DIR" | awk 'NR == 2 { print $4 }')
  required_kib=$(((DB_SIZE_BYTES + 67108864 + 1023) / 1024))
  [ "$available_kib" -ge "$required_kib" ] \
    || fail "the backup filesystem has less than database-size + 64 MiB free"
}

write_backup() {
  step "Write a full custom-format backup: $BACKUP_FILE"
  BACKUP_STAGE_DIR=$(mktemp -d "$WORK_DIR/.reset-backup.XXXXXXXX")
  local dump="$BACKUP_STAGE_DIR/${BACKUP_FILE##*/}"
  local checksum="$BACKUP_STAGE_DIR/${CHECKSUM_FILE##*/}"
  local digest actual expected
  if ! pg_dump --no-password --format=custom --create \
      --dbname="$TARGET_DB" --file="$dump"; then
    fail "the full backup failed; the database was not changed"
  fi
  [ -s "$dump" ] || fail "the full backup is empty; the database was not changed"
  if ! pg_restore --no-password --list "$dump" > /dev/null; then
    fail "the full backup failed validation; the database was not changed"
  fi
  digest=$(file_sha256 "$dump")
  printf '%s  %s\n' "$digest" "${BACKUP_FILE##*/}" > "$checksum"
  actual=$(file_sha256 "$dump")
  printf -v expected '%s  %s' "$actual" "${BACKUP_FILE##*/}"
  [ "$(< "$checksum")" = "$expected" ] \
    || fail "the full backup checksum failed validation; the database was not changed"

  # linkSync 原子拒绝已存在的目标（包括目录和符号链接）。先发布 dump 取得同名产物的
  # 写入权；只有成功取得它的调用才可以在校验文件发布失败时撤销该链接。
  node -e '
const { linkSync, unlinkSync } = require("node:fs")
const [dump, checksum, backupFile, checksumFile] = process.argv.slice(1)
linkSync(dump, backupFile)
try {
  linkSync(checksum, checksumFile)
} catch (error) {
  unlinkSync(backupFile)
  throw error
}
' "$dump" "$checksum" "$BACKUP_FILE" "$CHECKSUM_FILE" \
    || fail "cannot publish the full backup; the database was not changed"
}

# 解冻：先放开连接，再把快照库改回目标库名。改名必须先确认目标库名是空闲的（调用方负责先清掉本次
# 运行建出的新库），否则改名会失败。
unfreeze_database() {
  psql_database "$MAINTENANCE_DB" \
    -c "alter database \"$SNAPSHOT_DB\" allow_connections true" > /dev/null || return 1
  psql_database "$MAINTENANCE_DB" \
    -c "alter database \"$SNAPSHOT_DB\" rename to \"$TARGET_DB\"" > /dev/null || return 1
}

freeze_target_database() {
  step "Freeze the old database as $SNAPSHOT_DB"
  RENAME_STARTED=true
  psql_database "$MAINTENANCE_DB" \
    -c "alter database \"$TARGET_DB\" rename to \"$SNAPSHOT_DB\"" > /dev/null
  RENAMED=true
  psql_database "$MAINTENANCE_DB" \
    -c "alter database \"$SNAPSHOT_DB\" allow_connections false" > /dev/null
  # preflight 后仍可能有写入端抢在禁连前接入。禁连后不会再产生新会话，此时复查可把这个竞态
  # 收敛为安全失败；on_exit 会解冻并改回原名，本脚本从不主动终止会话。
  local sessions
  sessions=$(database_scalar "$MAINTENANCE_DB" \
    "select count(*) from pg_stat_activity
      where datname = '$SNAPSHOT_DB' and pid <> pg_backend_pid()")
  [ "$sessions" = 0 ] \
    || fail "refusing to reset: $sessions session(s) connected after preflight; the original database will be restored"
}

# 仅在 createdb 成功且取得临时库 OID 后，才允许失败恢复删除该库。
create_empty_database() {
  local arguments=(
    --no-password
    --maintenance-db="$MAINTENANCE_DB"
    --template=template0
    --owner="$DB_OWNER"
    --encoding="$DB_ENCODING"
    --locale-provider="$DB_LOCALE_PROVIDER"
  )
  case "$DB_LOCALE_PROVIDER" in
    libc)
      arguments+=(--lc-collate="$DB_COLLATE" --lc-ctype="$DB_CTYPE")
      ;;
    icu)
      arguments+=(--icu-locale="$DB_LOCALE")
      if [ -n "$DB_ICU_RULES" ]; then
        arguments+=(--icu-rules="$DB_ICU_RULES")
      fi
      ;;
    builtin)
      arguments+=(--builtin-locale="$DB_LOCALE")
      ;;
  esac
  if [ "$DB_TABLESPACE" != "pg_default" ]; then
    arguments+=(--tablespace="$DB_TABLESPACE")
  fi

  createdb "${arguments[@]}" "$PARTIAL_DB"
  CREATED_DB=$PARTIAL_DB
  local oid
  oid=$(database_scalar "$MAINTENANCE_DB" \
    "select oid from pg_database where datname = '$CREATED_DB'")
  [[ $oid =~ ^[1-9][0-9]*$ && $oid != "$ORIGINAL_OID" ]] || fail "cannot identify the new database"
  PARTIAL_OID=$oid
  if [ "$DB_CONNECTION_LIMIT" != "-1" ]; then
    psql_database "$MAINTENANCE_DB" \
      -c "alter database \"$PARTIAL_DB\" connection limit $DB_CONNECTION_LIMIT" > /dev/null
  fi
  psql_database "$MAINTENANCE_DB" \
    -c "alter database \"$PARTIAL_DB\" rename to \"$TARGET_DB\"" > /dev/null
  TARGET_REPLACED=true
}

replace_database() {
  freeze_target_database
  step "Create a completely empty database with the original metadata"
  create_empty_database
}

on_exit() {
  local status=$?
  # 清理和诊断不能抢先结束 trap；最终退出码由 status 决定。
  set +e
  if [ -n "$BACKUP_STAGE_DIR" ] && ! rm -rf -- "$BACKUP_STAGE_DIR"; then
    printf 'ERROR: cannot clean backup staging directory: %q\n' "$BACKUP_STAGE_DIR" >&2
    if [ "$status" -eq 0 ]; then
      status=1
    fi
  fi
  if [ "$CLEANUP_STARTED" = true ]; then
    if [ "$status" -ne 0 ]; then
      echo "ERROR: snapshot cleanup stopped after $CLEANUP_DROPPED deletion(s); completed deletions cannot be rolled back." >&2
    fi
    exit "$status"
  fi
  if [ "$status" -eq 0 ] || [ "$RENAME_STARTED" = false ]; then
    exit "$status"
  fi

  local state
  if [ "$TARGET_REPLACED" = false ]; then
    # 同一条查询取得三个名称的 OID，0 表示名称空闲。查询失败时不信任任何输出。
    state=$(database_scalar "$MAINTENANCE_DB" \
      "select concat_ws('|',
         coalesce((select oid::text from pg_database where datname = '$TARGET_DB'), '0'),
         coalesce((select oid::text from pg_database where datname = '$SNAPSHOT_DB'), '0'),
         coalesce((select oid::text from pg_database where datname = '$PARTIAL_DB'), '0'))") || state=
    if [ "$RENAMED" = false ] && [ "$state" = "$ORIGINAL_OID|0|0" ]; then
      exit "$status"
    elif [ -n "$PARTIAL_OID" ] && [ "$state" = "$PARTIAL_OID|$ORIGINAL_OID|0" ]; then
      TARGET_REPLACED=true
    elif [ "$state" = "0|$ORIGINAL_OID|0" ]; then
      CREATED_DB=
    elif [ -z "$PARTIAL_OID" ] || [ "$state" != "0|$ORIGINAL_OID|$PARTIAL_OID" ]; then
      echo "ERROR: database state unknown; no automatic recovery. Check $TARGET_DB, $SNAPSHOT_DB and $PARTIAL_DB (backup: $BACKUP_FILE)." >&2
      exit "$status"
    fi
  fi
  if [ "$TARGET_REPLACED" = true ]; then
    echo "Reset failed after the database was replaced; $TARGET_DB is empty and the" >&2
    echo "pre-reset database is frozen as $SNAPSHOT_DB (full backup: $BACKUP_FILE)." >&2
    exit "$status"
  fi

  echo "ERROR: reset failed; restoring the pre-reset state" >&2
  if [ -n "$CREATED_DB" ]; then
    # 先清掉本次建出的库，目标库名才会空闲；否则改名回退一定失败。
    if psql_database "$MAINTENANCE_DB" \
        -c "drop database if exists \"$CREATED_DB\" with (force)" > /dev/null; then
      echo "Dropped the incomplete database $CREATED_DB" >&2
    else
      echo "ERROR: could not confirm removal of $CREATED_DB; check its identity before manual cleanup" >&2
    fi
  fi
  if unfreeze_database; then
    echo "The original database is back in place: $TARGET_DB (backup kept: $BACKUP_FILE)" >&2
  else
    echo "ERROR: could not confirm restoration of $SNAPSHOT_DB to $TARGET_DB; check both names and connection status (backup: $BACKUP_FILE)." >&2
  fi
  exit "$status"
}

main() {
  while [ $# -gt 0 ]; do
    case "$1" in
      --cleanup-snapshots)
        CLEANUP_SNAPSHOTS=true
        shift
        ;;
      --dry-run)
        DRY_RUN=true
        shift
        ;;
      --yes)
        ASSUME_YES=true
        shift
        ;;
      --work-dir)
        require_option_value "--work-dir" "$#" "${2:-}"
        WORK_DIR=$2
        shift 2
        ;;
      --host)
        require_option_value "--host" "$#" "${2:-}"
        CLI_HOST=$2
        shift 2
        ;;
      --port)
        require_option_value "--port" "$#" "${2:-}"
        CLI_PORT=$2
        shift 2
        ;;
      --username)
        require_option_value "--username" "$#" "${2:-}"
        CLI_USERNAME=$2
        shift 2
        ;;
      --database)
        require_option_value "--database" "$#" "${2:-}"
        CLI_DATABASE=$2
        shift 2
        ;;
      -h | --help)
        usage
        return
        ;;
      *)
        usage >&2
        fail "unknown argument"
        ;;
    esac
  done

  require_command psql
  configure_connection "$CLI_HOST" "$CLI_PORT" "$CLI_USERNAME" "$CLI_DATABASE"
  resolve_target_database
  if [ "$CLEANUP_SNAPSHOTS" = true ]; then
    cleanup_snapshots
    return
  fi

  WORK_DIR=$(resolve_absolute_path "$WORK_DIR")
  configure_paths
  preflight
  show_plan

  if [ "$DRY_RUN" = true ]; then
    echo
    echo "Dry-run complete: nothing was written and the database was not changed."
    return
  fi

  confirm_operation
  prepare_work_directory
  write_backup
  replace_database

  echo
  echo "Database reset complete."
  echo "  full backup:     $BACKUP_FILE"
  echo "  backup checksum: $CHECKSUM_FILE"
  echo "  frozen snapshot: $SNAPSHOT_DB"
  echo
  echo "Next:"
  echo "  1. Apply the current schema with the external schema/Flyway initialization."
  echo "  2. Start the product and sync the settings back in."
}

trap on_exit EXIT
main "$@"
