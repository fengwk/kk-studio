#!/bin/sh
# 创建私有存储桶；各 Compose 栈的 `minio-init` 共用，桶已属于当前账号时直接成功。
set -eu

: "${MINIO_ROOT_USER:?MINIO_ROOT_USER is required}"
: "${MINIO_ROOT_PASSWORD:?MINIO_ROOT_PASSWORD is required}"
: "${MINIO_BUCKET:?MINIO_BUCKET is required}"
# 签名地区与 Studio 读取同一个变量。
region=${KK_STUDIO_STORAGE_S3_REGION:-us-east-1}

case "$MINIO_ROOT_USER$MINIO_ROOT_PASSWORD" in
  *[[:cntrl:]]*) echo "MINIO_ROOT_USER and MINIO_ROOT_PASSWORD must not contain control characters" >&2; exit 1 ;;
esac

# curl 配置文件的双引号字符串用反斜杠转义。
quote() { printf '%s' "$1" | sed 's/[\\"]/\\&/g'; }

# 凭据经 stdin 传给 curl，不出现在进程参数里。
response=$(printf 'user = "%s:%s"\n' "$(quote "$MINIO_ROOT_USER")" "$(quote "$MINIO_ROOT_PASSWORD")" |
  curl --config - --silent --show-error --connect-timeout 5 --max-time 30 --write-out '\n%{http_code}' \
    --aws-sigv4 "aws:amz:$region:s3" --request PUT "http://minio:9000/$MINIO_BUCKET")
status=$(printf '%s\n' "$response" | tail -n 1)
code=$(printf '%s\n' "$response" | sed -n 's/.*<Code>\([A-Za-z]*\)<\/Code>.*/\1/p')

case "$status:$code" in
  200:*) echo "created bucket $MINIO_BUCKET" ;;
  409:BucketAlreadyOwnedByYou) echo "bucket $MINIO_BUCKET already exists" ;;
  *) echo "cannot create bucket $MINIO_BUCKET: HTTP $status $code" >&2; exit 1 ;;
esac
