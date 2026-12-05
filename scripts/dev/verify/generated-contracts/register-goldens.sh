#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$SCRIPT_DIR/../../lib/repo-root.sh"
resolve_repo_root "$SCRIPT_DIR"
cd "$REPO_ROOT"

MODE=${1:-}
if [[ "$MODE" != "--write" && "$MODE" != "--check" ]]; then
  echo "usage: $0 --write|--check" >&2
  exit 2
fi

PROTO=platform/daemon-server/src/main/protocol/control.proto
FIXTURE_DIR=platform/daemon-server/src/main/protocol/golden/register
TEMP=$(mktemp -d)
trap 'rm -rf "$TEMP"' EXIT HUP INT TERM

for message in Register RegisterAck; do
  case "$message" in
    Register) name=register ;;
    RegisterAck) name=register-ack ;;
  esac
  output="$TEMP/$name.bin"
  protoc --proto_path=. --encode="kkstudio.environment.control.$message" "$PROTO" \
    < "$FIXTURE_DIR/$name.textproto" > "$output"
  if [[ "$MODE" == "--write" ]]; then
    cp "$output" "$FIXTURE_DIR/$name.bin"
  elif ! cmp -s "$output" "$FIXTURE_DIR/$name.bin"; then
    echo "raw protobuf golden is stale: $FIXTURE_DIR/$name.bin (run $SCRIPT_DIR/register-goldens.sh --write)" >&2
    exit 1
  fi
done
