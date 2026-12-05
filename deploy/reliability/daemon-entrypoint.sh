#!/bin/bash
# Start the Environment bound by the reliability stack.
set -euo pipefail

export PATH=/usr/local/bin:/usr/bin:/bin

dist="${KK_STUDIO_DAEMON_DIST:-/opt/kk-studio/daemon}"
environment_name="${KK_STUDIO_DAEMON_ENVIRONMENT_NAME:-}"

if [[ -z "$environment_name" ]]; then
  echo "ERROR: KK_STUDIO_DAEMON_ENVIRONMENT_NAME must be set." >&2
  exit 1
fi
if [[ ! -x "$dist/kk-cli" ]]; then
  echo "ERROR: kk-cli is missing or not executable: $dist/kk-cli" >&2
  exit 1
fi

# The named workspace is provisioned with a private .kk-studio directory by workspace-init.
exec "$dist/kk-cli" daemon start "$environment_name" --card-root /workspace/.kk-studio/environments
