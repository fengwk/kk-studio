#!/bin/bash
set -eu
if [[ "${1:-}" == "--version" ]]; then
  printf 'v24.22.1\n'
  exit 0
fi
exec /bin/bash "$@"
