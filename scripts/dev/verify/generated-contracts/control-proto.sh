#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$SCRIPT_DIR/../../lib/repo-root.sh"
resolve_repo_root "$SCRIPT_DIR"

PROTO_DIR="$REPO_ROOT/server/platform/daemon-server/src/main/protocol"
FRONTEND="$REPO_ROOT/client/web"
PLUGIN="$FRONTEND/node_modules/.bin/protoc-gen-es"
OUTPUT_DIR="$FRONTEND/src/shared/api/generated"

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
PROTOS=()
while IFS= read -r proto; do
  PROTOS[${#PROTOS[@]}]=${proto#./}
done < <(cd "$PROTO_DIR" && find . -type f -name '*.proto' -print | LC_ALL=C sort)
protoc --proto_path="$PROTO_DIR" --plugin="protoc-gen-es=$PLUGIN" \
  --es_out="$TEMP_DIR" --es_opt=target=ts "${PROTOS[@]}"

GENERATED_COUNT=0
while IFS= read -r generated; do
  GENERATED_COUNT=$((GENERATED_COUNT + 1))
done < <(cd "$OUTPUT_DIR" && find . -type f -name '*_pb.ts' -print | LC_ALL=C sort)
if [ "${1:-}" = "--check" ] && [ "$GENERATED_COUNT" -ne "${#PROTOS[@]}" ]; then
  echo "ERROR: generated browser protocol file set is stale; run scripts/dev/verify/generated-contracts/write.sh" >&2
  exit 1
fi

for proto in "${PROTOS[@]}"; do
  name=${proto%.proto}
  generated="$TEMP_DIR/${name}_pb.ts"
  normalized="$TEMP_DIR/${name}.ts"
  # Remove the blanket lint suppression and trailing blank lines from plugin output.
  awk '/^\/\* eslint-disable \*\/$/ { next } /^$/ { blanks++; next }
    { while (blanks > 0) { print ""; blanks-- } print }' "$generated" > "$normalized"
  output="$OUTPUT_DIR/${name}_pb.ts"

  if [ "${1:-}" = "--check" ]; then
    if ! cmp -s "$output" "$normalized"; then
      echo "ERROR: $output is stale; run scripts/dev/verify/generated-contracts/write.sh" >&2
      diff -u "$output" "$normalized" || true
      exit 1
    fi
  else
    mkdir -p "$(dirname "$output")"
    cp "$normalized" "$output"
  fi
done

# Only prune managed files after all current outputs were written successfully.
if [ "${1:-}" != "--check" ]; then
  while IFS= read -r -d '' output; do
    name=${output#"$OUTPUT_DIR/"}
    if [ ! -f "$PROTO_DIR/${name%_pb.ts}.proto" ]; then
      rm "$output"
    fi
  done < <(find "$OUTPUT_DIR" -type f -name '*_pb.ts' -print0)
fi
