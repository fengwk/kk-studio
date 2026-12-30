#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../../../environment"

[[ $(uname -s) == Linux && $(uname -m) == x86_64 ]] || { echo 'Linux amd64 is required' >&2; exit 1; }
node=$(command -v node)
go=$(command -v go)
[[ $node == /* && $go == /* && -x $node && -x $go ]] || { echo 'Absolute Node and Go executable paths are required' >&2; exit 1; }
node=$(realpath "$node")
go=$(realpath "$go")
major=$(NODE_OPTIONS= NODE_PATH= "$node" -p 'process.versions.node.split(".")[0]')
[[ $major =~ ^[0-9]+$ && $major -ge 24 ]] || { echo 'Node >= 24 is required' >&2; exit 1; }

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/home"
archives=${KK_LSP_TEST_ARCHIVES:-$work/archives}
if [[ -n ${KK_LSP_TEST_ARCHIVES:-} && ( $archives != /* || ! -d $archives ) ]]; then
  echo 'KK_LSP_TEST_ARCHIVES must be an absolute directory' >&2
  exit 1
fi
GOENV=off GOTOOLCHAIN=local "$go" test -race -c -o "$work/lsp.test" ./internal/lsp
if [[ -z ${KK_LSP_TEST_ARCHIVES:-} ]]; then
  mkdir "$archives"
  "$work/lsp.test" -test.v -test.timeout=20m -test.run '^TestDownloadLinuxReleaseArchives$' -lsp-download-dir="$archives"
fi
env -i PATH=/usr/bin:/bin HOME="$work/home" TMPDIR="$work" GOMAXPROCS="${GOMAXPROCS:-2}" \
  KK_LSP_TEST_NODE="$node" KK_LSP_TEST_GO="$go" \
  KK_LSP_TEST_ARCHIVES="$archives" "$work/lsp.test" -test.v -test.timeout=15m \
  -test.run '^(TestPinnedReleases|TestLinuxReleaseQueries)$'
