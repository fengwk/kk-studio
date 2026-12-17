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

PROTO_DIR=server/platform/daemon-server/src/main/protocol
FIXTURE_DIR="$PROTO_DIR/golden/register"
TEMP=$(mktemp -d)
trap 'rm -rf "$TEMP"' EXIT HUP INT TERM

generate_fixture() {
  local message=$1 fixture=$2 output="$TEMP/fixture.bin"
  protoc --proto_path="$PROTO_DIR" --encode="kkstudio.environment.control.$message" control.proto local_agent.proto \
    < "$fixture.textproto" > "$output"
  if [[ "$MODE" == "--write" ]]; then
    cp "$output" "$fixture.bin"
  elif ! cmp -s "$output" "$fixture.bin"; then
    echo "raw protobuf golden is stale: $fixture.bin (run $SCRIPT_DIR/register-goldens.sh --write)" >&2
    exit 1
  fi
}

generate_fixture Register "$FIXTURE_DIR/register"
generate_fixture RegisterAck "$FIXTURE_DIR/register-ack"
for input in "$FIXTURE_DIR"/../local-turn/*.textproto; do
  [[ -f "$input" ]] || continue
  name=${input##*/}
  generate_fixture "${name%%.*}" "${input%.textproto}"
done
generate_fixture Envelope "$PROTO_DIR/golden/environment-config"
