#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$SCRIPT_DIR/../../lib/repo-root.sh"
resolve_repo_root "$SCRIPT_DIR"

PROTO_DIR="$REPO_ROOT/platform/daemon-server/src/main/protocol"
PROTO="$PROTO_DIR/control.proto"
FRONTEND="$REPO_ROOT/frontend"
PLUGIN="$FRONTEND/node_modules/.bin/protoc-gen-es"
OUTPUT="$FRONTEND/src/shared/api/generated/control_pb.ts"

if ! command -v protoc >/dev/null 2>&1; then
  echo "ERROR: protoc is required to generate the browser control protocol" >&2
  exit 1
fi
if [ ! -x "$PLUGIN" ]; then
  echo "ERROR: install frontend dependencies to provide @bufbuild/protoc-gen-es" >&2
  exit 1
fi

TEMP_DIR=$(mktemp -d)
trap 'rm -rf "$TEMP_DIR"' EXIT
protoc --proto_path="$PROTO_DIR" --plugin="protoc-gen-es=$PLUGIN" \
  --es_out="$TEMP_DIR" --es_opt=target=ts "$PROTO"
GENERATED="$TEMP_DIR/control.ts"
# Remove the blanket lint suppression and trailing blank lines from the plugin output.
awk '/^\/\* eslint-disable \*\/$/ { next } /^$/ { blanks++; next }
  { while (blanks > 0) { print ""; blanks-- } print }' "$TEMP_DIR/control_pb.ts" > "$GENERATED"

if [ "${1:-}" = "--check" ]; then
  if ! cmp -s "$OUTPUT" "$GENERATED"; then
    echo "ERROR: $OUTPUT is stale; run scripts/dev/verify/generated-contracts/write.sh" >&2
    diff -u "$OUTPUT" "$GENERATED" || true
    exit 1
  fi
else
  cp "$GENERATED" "$OUTPUT"
fi
