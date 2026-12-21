#!/bin/sh
# kk-studio MinIO 私有桶一次性初始化；各 Compose 栈的 `minio-init` 共用。
#
# 凭据只从环境读取，并仅作为 mc 的位置参数传入，不由脚本回显。
set -eu

if [ "$#" -ne 0 ]; then
  echo "usage: init-bucket.sh" >&2
  exit 2
fi

: "${MINIO_ROOT_USER:?MINIO_ROOT_USER is required}"
: "${MINIO_ROOT_PASSWORD:?MINIO_ROOT_PASSWORD is required}"
: "${MINIO_BUCKET:?MINIO_BUCKET is required}"

alias_name=${MINIO_ALIAS:-local}
endpoint=${MINIO_ENDPOINT:-http://minio:9000}

mc alias set "$alias_name" "$endpoint" "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" >/dev/null
mc mb --ignore-existing "$alias_name/$MINIO_BUCKET"
mc anonymous set none "$alias_name/$MINIO_BUCKET"
mc stat "$alias_name/$MINIO_BUCKET"
