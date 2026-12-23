#!/bin/sh
# 创建私有存储桶；各 Compose 栈的 `minio-init` 共用，桶已存在时直接成功。
set -eu

: "${MINIO_ROOT_USER:?MINIO_ROOT_USER is required}"
: "${MINIO_ROOT_PASSWORD:?MINIO_ROOT_PASSWORD is required}"
: "${MINIO_BUCKET:?MINIO_BUCKET is required}"

# 凭据经 stdin 传给 curl，不出现在进程参数里。
status=$(printf 'user = "%s:%s"\n' "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" |
  curl --config - --silent --show-error --output /dev/null --write-out '%{http_code}' \
    --aws-sigv4 aws:amz:us-east-1:s3 --request PUT "http://minio:9000/$MINIO_BUCKET")

case "$status" in
  200) echo "created bucket $MINIO_BUCKET" ;;
  409) echo "bucket $MINIO_BUCKET already exists" ;;
  *) echo "cannot create bucket $MINIO_BUCKET: HTTP $status" >&2; exit 1 ;;
esac
