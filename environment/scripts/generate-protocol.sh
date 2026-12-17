#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
PROTO_DIR="$ROOT/server/platform/daemon-server/src/main/protocol"
GO_PACKAGE=github.com/fengwk/kk-studio/environment/internal/protocol
OUT_DIR=${1:-"$ROOT/environment"}
if [[ "$OUT_DIR" != /* ]]; then
  OUT_DIR="$ROOT/$OUT_DIR"
fi
mkdir -p "$OUT_DIR"

PROTOS=()
while IFS= read -r proto; do
  PROTOS[${#PROTOS[@]}]=${proto#./}
done < <(cd "$PROTO_DIR" && find . -type f -name '*.proto' -print | LC_ALL=C sort)

# Go emits every file into the shared package directory, so distinct relative paths
# must not collapse to the same generated basename.
PROTO_NAMES=()
PROTO_PATHS=()
for proto in "${PROTOS[@]}"; do
  name=$(basename "$proto" .proto)
  index=0
  while [ "$index" -lt "${#PROTO_NAMES[@]}" ]; do
    if [ "${PROTO_NAMES[$index]}" = "$name" ]; then
      echo "duplicate Go output name for proto paths: ${PROTO_PATHS[$index]} and $proto" >&2
      exit 1
    fi
    index=$((index + 1))
  done
  PROTO_NAMES[${#PROTO_NAMES[@]}]=$name
  PROTO_PATHS[${#PROTO_PATHS[@]}]=$proto
done

PROTOC_ARGS=(--proto_path="$PROTO_DIR" --go_out="$OUT_DIR" --go_opt=module=github.com/fengwk/kk-studio/environment)
for proto in "${PROTOS[@]}"; do
  PROTOC_ARGS[${#PROTOC_ARGS[@]}]="--go_opt=M${proto}=${GO_PACKAGE}"
done
protoc "${PROTOC_ARGS[@]}" "${PROTOS[@]}"
