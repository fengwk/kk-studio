#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
shopt -s failglob

# Independent Daemon CI supplies a space-separated subset.
globs=${1:-'scripts/*/tests/*.test.mjs scripts/dev/verify/*/tests/*.test.mjs deploy/test/mock/*.test.mjs'}
files=( $globs )
if (( ${#files[@]} == 0 )); then
  echo 'no repository script tests discovered' >&2
  exit 1
fi
node --test "${files[@]}"
