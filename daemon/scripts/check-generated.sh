#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
TEMP=$(mktemp -d)
trap 'rm -rf "$TEMP"' EXIT HUP INT TERM
"$ROOT/daemon/scripts/generate-protocol.sh" "$TEMP"
PROTO_DIR="$ROOT/platform/daemon-server/src/main/protocol"
PROTOS=()
while IFS= read -r proto; do
  PROTOS[${#PROTOS[@]}]=${proto#./}
done < <(cd "$PROTO_DIR" && find . -type f -name '*.proto' -print | LC_ALL=C sort)

shopt -s nullglob
GENERATED=("$ROOT"/daemon/internal/protocol/*.pb.go)
if [ "${#GENERATED[@]}" -ne "${#PROTOS[@]}" ]; then
  echo "generated protocol file set is stale; run daemon/scripts/generate-protocol.sh" >&2
  exit 1
fi
for proto in "${PROTOS[@]}"; do
  name=$(basename "$proto" .proto)
  generated="$ROOT/daemon/internal/protocol/$name.pb.go"
  candidate="$TEMP/internal/protocol/$name.pb.go"
  if [ ! -f "$generated" ] || [ ! -f "$candidate" ] || ! cmp -s "$generated" "$candidate"; then
    echo "generated protocol code is stale: $generated; run daemon/scripts/generate-protocol.sh" >&2
    exit 1
  fi
done
