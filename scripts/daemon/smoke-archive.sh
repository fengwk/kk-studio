#!/usr/bin/env bash
# Validate and execute a Daemon release archive on its native host.
set -euo pipefail

fail() { echo "ERROR: $*" >&2; exit 1; }
[ "$#" -eq 1 ] || fail 'usage: smoke-archive.sh <archive.tar.gz>'
archive=$1
[ -s "$archive" ] || fail "archive is missing or empty: $archive"
name=${archive##*/}
[[ $name =~ ^kk-cli-v[0-9A-Za-z._+-]+-(linux|macos)-(amd64|arm64)\.tar\.gz$ ]] ||
  fail "unexpected archive name: $name"
platform=${BASH_REMATCH[1]}-${BASH_REMATCH[2]}
expected_version=${name#kk-cli-v}
expected_version=${expected_version%-"$platform".tar.gz}
case "$(uname -s)" in Linux) host=linux ;; Darwin) host=macos ;; *) fail 'unsupported smoke host' ;; esac
case "$(uname -m)" in x86_64|amd64) arch=amd64 ;; aarch64|arm64) arch=arm64 ;; *) fail 'unsupported smoke architecture' ;; esac
[ "$platform" = "$host-$arch" ] || fail "archive $platform does not match host $host-$arch"
paths=$(tar -tzf "$archive") || fail 'cannot list archive'
while IFS= read -r path; do
  case "$path" in /*|../*|..|*/../*|*/..|*\\*|*:) fail "unsafe archive path: $path" ;; esac
done <<<"$paths"
tmp=$(mktemp -d "${TMPDIR:-/tmp}/kk-cli-smoke.XXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
tar -xzf "$archive" -C "$tmp"
binary="$tmp/kk-cli"
[ -x "$binary" ] || fail 'archive is missing executable kk-cli'
[ -f "$tmp/runtime/code-server/out/node/entry.js" ] || fail 'archive is missing bundled code-server'
[ -f "$tmp/ide-extension/extension.cjs" ] || fail 'archive is missing IDE extension'
for runtime_file in bridge.cjs documents.cjs framing.cjs host-actions.cjs package.json; do
  [ -f "$tmp/ide-extension/$runtime_file" ] || fail "archive is missing IDE extension runtime file: $runtime_file"
done
[ -z "$(find "$tmp/ide-extension" -name '*.test.cjs' -print -quit)" ] || fail 'release archive unexpectedly contains the IDE extension test suite'
[ -f "$tmp/runtime-manifest.json" ] || fail 'archive is missing runtime manifest'
[ -f "$tmp/LICENSE" ] && [ -f "$tmp/THIRD_PARTY_NOTICES" ] || fail 'archive is missing legal notices'
code_server="$tmp/runtime/code-server"
node="$code_server/lib/node"
[ -x "$node" ] || fail 'archive is missing executable bundled Node'
script_dir=$(cd "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
probe="$code_server/lib/vscode/.kk-studio-smoke-runtime.mjs"
cp -- "$script_dir/smoke-runtime.mjs" "$probe"
env -u NODE_OPTIONS -u NODE_PATH -u npm_config_arch "$node" "$probe" || fail 'bundled code-server runtime smoke failed'
env -u NODE_OPTIONS -u NODE_PATH "$node" "$script_dir/smoke-localagent.mjs" "$tmp" "$expected_version" || fail 'bundled LocalAgent runtime smoke failed'
version=$("$binary" --version 2>&1) || fail 'daemon --version failed'
[[ $version =~ ^kk-cli\ [0-9A-Za-z._+-]+$ ]] || fail "unexpected daemon version output: $version"
[ "$version" = "kk-cli $expected_version" ] || fail 'daemon version does not match archive name'
"$binary" --help >/dev/null || fail 'kk-cli --help failed'
echo "archive smoke ok: $name ($version)"
