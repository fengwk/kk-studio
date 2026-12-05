#!/bin/bash
# Start the Environment card provisioned for the reliability stack.
set -euo pipefail

export PATH=/usr/local/bin:/usr/bin:/bin

dist="${KK_STUDIO_DAEMON_DIST:-/opt/kk-studio/daemon}"
card_root="${KK_STUDIO_DAEMON_CARD_ROOT:-/workspace/.kk-studio/environments}"
environment_id="${KK_STUDIO_DAEMON_ENVIRONMENT_ID:-22222222-2222-2222-2222-222222222222}"

if [[ ! "$environment_id" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]]; then
  echo "ERROR: KK_STUDIO_DAEMON_ENVIRONMENT_ID must be a canonical Environment UUID." >&2
  exit 1
fi
if [[ ! -x "$dist/kk-cli" ]]; then
  echo "ERROR: kk-cli is missing or not executable: $dist/kk-cli" >&2
  exit 1
fi

case "$card_root" in
  /*) ;;
  *) echo "ERROR: kk-cli card root must be absolute." >&2; exit 1 ;;
esac
# NewStoreAt verifies this parent and the mounted card root are private and user-owned.
card_parent=$(dirname "$card_root")
(umask 077 && mkdir -p "$card_parent")
chmod 700 "$card_parent"
exec "$dist/kk-cli" daemon start "$environment_id" --card-root "$card_root"
