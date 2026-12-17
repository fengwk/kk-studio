#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TEMP=$(mktemp -d)
trap 'rm -rf "$TEMP"' EXIT HUP INT TERM
"$ROOT/environment/scripts/generate-protocol.sh" "$TEMP"
PROTO_DIR="$ROOT/server/platform/daemon-server/src/main/protocol"
PROTOS=()
while IFS= read -r proto; do
  PROTOS[${#PROTOS[@]}]=${proto#./}
done < <(cd "$PROTO_DIR" && find . -type f -name '*.proto' -print | LC_ALL=C sort)

shopt -s nullglob
GENERATED=("$ROOT"/environment/internal/protocol/*.pb.go)
if [ "${#GENERATED[@]}" -ne "${#PROTOS[@]}" ]; then
  echo "generated protocol file set is stale; run environment/scripts/generate-protocol.sh" >&2
  exit 1
fi
for proto in "${PROTOS[@]}"; do
  name=$(basename "$proto" .proto)
  generated="$ROOT/environment/internal/protocol/$name.pb.go"
  candidate="$TEMP/internal/protocol/$name.pb.go"
  if [ ! -f "$generated" ] || [ ! -f "$candidate" ] || ! cmp -s "$generated" "$candidate"; then
    echo "generated protocol code is stale: $generated; run environment/scripts/generate-protocol.sh" >&2
    exit 1
  fi
done
