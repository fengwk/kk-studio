#!/bin/bash
# Deterministic test-only command run by the real shell tool on daemon-a.
set -euo pipefail

cli=/opt/kk-studio/daemon/kk-cli
run_id=$(node -e 'process.stdout.write(require("node:crypto").randomUUID())')
dir=/workspace/.kk-studio-z0-env-exec-cp/$run_id
src=$dir/source.bin
dst=$dir/copy.bin
# Execution commands already run in a deployment; use the seeded decimal environment IDs.
env_a=32
env_b=33
payload=KK_STUDIO_Z0_CLI_COPY_PAYLOAD_alpha42_omega7

mkdir -p "$dir"
printf '%s' "$payload" > "$src"
source_output=$(cat "$src")
test "$source_output" = "$payload"

"$cli" environment exec "$env_b" --cwd /workspace -- sh -c 'mkdir -p "$1" && printf once >> "$1/exec-marker"' -- "$dir"
cp_json=$("$cli" --json environment copy --from "$env_a" --to "$env_b" --src "$src" --dst "$dst")
cp_compact=$(printf '%s' "$cp_json" | node -e '
let value = ""
process.stdin.on("data", (chunk) => { value += chunk })
process.stdin.on("end", () => {
  const result = JSON.parse(value)
  if (Object.keys(result).sort().join(",") !== "operationId,status"
    || typeof result.operationId !== "string"
    || !/^[1-9][0-9]{0,18}$/.test(result.operationId)
    || BigInt(result.operationId) > 9223372036854775807n
    || result.status !== "COMPLETE") {
    process.exit(1)
  }
  process.stdout.write(JSON.stringify(result))
})')

target_bytes=$("$cli" environment exec "$env_b" --cwd /workspace -- sh -c '
  test "$(cat "$1/exec-marker")" = once && base64 -w0 "$2"
' -- "$dir" "$dst")
source_bytes=$(base64 -w0 "$src")
expected_bytes=$(printf '%s' "$payload" | base64 -w0)
test "$source_bytes" = "$expected_bytes"
test "$target_bytes" = "$source_bytes"
printf 'Z0_CLI_ENV_EXEC_SOURCE=%s\nZ0_CLI_ENV_EXEC_ONCE=true\nZ0_CLI_CP_JSON=%s\nZ0_CLI_TARGET_BYTES_VERIFIED=true\nZ0_CLI_SOURCE_RETAINED=true\n' \
  "$source_output" "$cp_compact"
