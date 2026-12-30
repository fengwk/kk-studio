#!/usr/bin/env bash
# Build and stage an official Daemon release archive for one supported platform.
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
if [ -n "${KK_STUDIO_REPO_ROOT:-}" ]; then
  REPO_ROOT=$(cd "$KK_STUDIO_REPO_ROOT" && pwd -P)
else
  REPO_ROOT=$SCRIPT_DIR
  while [ "$REPO_ROOT" != "/" ] && [ ! -e "$REPO_ROOT/.git" ]; do REPO_ROOT=$(dirname "$REPO_ROOT"); done
  [ -e "$REPO_ROOT/.git" ] || { echo 'ERROR: cannot locate repository root' >&2; exit 1; }
fi
DAEMON_DIR="$REPO_ROOT/environment"
MANIFEST="$DAEMON_DIR/runtime-manifest.json"
EXTENSION="$DAEMON_DIR/ide-extension"
BRIDGE="$DAEMON_DIR/localagent-bridge"
RELEASE_ROOT="$REPO_ROOT/environment/release"
THIRD_PARTY_NOTICES="$DAEMON_DIR/THIRD_PARTY_NOTICES"
GO_BIN=${GO_BIN:-go}
NODE_BIN=${NODE_BIN:-node}
WORK_DIR=
STAGING_DIR=
trap 'if [ -n "$WORK_DIR" ]; then rm -rf -- "$WORK_DIR"; fi; if [ -n "$STAGING_DIR" ]; then rm -rf -- "$STAGING_DIR"; fi' EXIT

usage() {
  echo 'Usage: scripts/daemon/prepare-release.sh <tag> <os> <arch>'
  echo 'Stages a Daemon tar.gz and its SHA256 and metadata under environment/release/<os>-<arch>.'
  echo 'Requires Node 24+ and npm on PATH to build the locked LocalAgent bundle.'
  echo 'IDE_ARCHIVE_DIR may point to the pinned code-server release archives instead of downloading them.'
}
die() { echo "ERROR: $*" >&2; exit 1; }
sha256_of() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }

main() {
  if [ "$#" -eq 1 ] && { [ "$1" = -h ] || [ "$1" = --help ]; }; then usage; return 0; fi
  [ "$#" -eq 3 ] || { usage >&2; return 2; }
  local tag=$1 os=$2 arch=$3 goos release_key version platform
  [[ $tag =~ ^v[0-9A-Za-z._+-]{1,64}$ ]] || die 'invalid release tag'
  [[ $os =~ ^(linux|macos|windows)$ && $arch =~ ^(amd64|arm64)$ ]] || die 'unsupported platform'
  if [ "$os" = windows ] && [ "$arch" = arm64 ]; then die 'windows-arm64 has no bundled code-server runtime'; fi
  case "$os" in linux) goos=linux ;; macos) goos=darwin ;; windows) goos=windows ;; esac
  release_key="$os-$arch"
  [ -x "$GO_BIN" ] || command -v "$GO_BIN" >/dev/null 2>&1 || die "missing Go compiler: $GO_BIN"
  [ -f "$MANIFEST" ] || die "runtime manifest missing: $MANIFEST"
  [ -d "$EXTENSION" ] || die "IDE extension missing: $EXTENSION"
  [ -s "$REPO_ROOT/LICENSE" ] || die 'LICENSE is missing'
  [ -s "$THIRD_PARTY_NOTICES" ] || die 'THIRD_PARTY_NOTICES is missing'
  version=$(sed -n 's/^var DaemonVersion = "\([^"]*\)"$/\1/p' "$DAEMON_DIR/internal/config/version.go")
  [ -n "$version" ] || die 'cannot read the daemon version'
  [ "$tag" = "v$version" ] || die "release tag must equal the daemon version v$version"
  platform=$("$NODE_BIN" -e 'const m=require(process.argv[1]);const k=process.argv[2];const a=m.codeServer?.[k];if(!a)process.exit(2);process.stdout.write(JSON.stringify(a))' "$MANIFEST" "$release_key") || die "runtime manifest has no asset for $release_key"
  local runtime_url runtime_sha server_version
  runtime_url=$(printf '%s' "$platform" | "$NODE_BIN" -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>process.stdout.write(JSON.parse(s).url))')
  runtime_sha=$(printf '%s' "$platform" | "$NODE_BIN" -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>process.stdout.write(JSON.parse(s).sha256))')
  server_version=$("$NODE_BIN" -e 'process.stdout.write(String(JSON.parse(require("node:fs").readFileSync(process.argv[1], "utf8")).codeServerVersion))' "$MANIFEST")
  [[ $runtime_url =~ ^https://github\.com/fengwk/code-server/releases/download/ ]] || die 'runtime URL is not an approved code-server release asset'
  [[ $runtime_sha =~ ^[0-9a-f]{64}$ ]] || die 'runtime SHA256 is not pinned'
  local node_version node_license_url node_license_sha node_name
  node_version=$("$NODE_BIN" -p 'require(process.argv[1]).localAgentNode.version' "$MANIFEST")
  node_license_url=$("$NODE_BIN" -p 'require(process.argv[1]).localAgentNode.licenseUrl' "$MANIFEST")
  node_license_sha=$("$NODE_BIN" -p 'require(process.argv[1]).localAgentNode.licenseSha256' "$MANIFEST")
  [[ $node_version =~ ^24\.[0-9]+\.[0-9]+$ ]] || die 'manifest must pin Node 24'
  [ "$node_license_url" = "https://raw.githubusercontent.com/nodejs/node/v$node_version/LICENSE" ] || die 'incorrect Node license source'
  [[ $node_license_sha =~ ^[0-9a-f]{64}$ ]] || die 'Node license SHA256 is not pinned'
  local commit epoch artifact checksum metadata bin_name
  commit=$(git -C "$REPO_ROOT" rev-parse --verify 'HEAD^{commit}') || die 'cannot resolve Git HEAD'
  epoch=$(git -C "$REPO_ROOT" show -s --format=%ct "$commit") || die 'cannot resolve commit timestamp'
  artifact="kk-cli-${tag}-${os}-${arch}.tar.gz"
  checksum="$artifact.sha256"
  metadata="kk-cli-${tag}-${os}-${arch}.json"
  if [ "$os" = windows ]; then bin_name=kk-cli.exe; node_name=node.exe; else bin_name=kk-cli; node_name=node; fi
  local host_goos='' host_arch native=false
  case "$(uname -s)" in Linux) host_goos=linux ;; Darwin) host_goos=darwin ;; esac
  host_arch=$(uname -m)
  case "$host_arch" in x86_64) host_arch=amd64 ;; aarch64) host_arch=arm64 ;; esac
  if [ "$goos" = "$host_goos" ] && [ "$arch" = "$host_arch" ]; then native=true; fi
  WORK_DIR=$(mktemp -d "${TMPDIR:-/tmp}/kk-cli-release.XXXXXX")
  STAGING_DIR=$(mktemp -d "$(dirname "$RELEASE_ROOT")/.kk-cli-stage.XXXXXX")
  mkdir -p "$STAGING_DIR/runtime/code-server" "$STAGING_DIR/runtime/localagent" "$STAGING_DIR/ide-extension"
  (cd "$DAEMON_DIR" && GOOS="$goos" GOARCH="$arch" CGO_ENABLED=0 "$GO_BIN" build -trimpath -ldflags "-X github.com/fengwk/kk-studio/environment/internal/config.DaemonVersion=$version" -o "$WORK_DIR/$bin_name" ./cmd/kk-cli)
  [ -x "$WORK_DIR/$bin_name" ] || die 'daemon build is not executable'
  if [ "$native" = true ]; then
    [ "$("$WORK_DIR/$bin_name" --version)" = "kk-cli $version" ] || die '--version mismatch'
  fi
  local runtime_archive
  runtime_archive="$WORK_DIR/code-server.tar.gz"
  if [ -n "${IDE_ARCHIVE_DIR:-}" ]; then
    cp "$IDE_ARCHIVE_DIR/${runtime_url##*/}" "$runtime_archive"
  else
    curl -q --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --output "$runtime_archive" "$runtime_url"
  fi
  [ "$(sha256_of "$runtime_archive")" = "$runtime_sha" ] || die 'code-server SHA256 mismatch'
  tar -xzf "$runtime_archive" -C "$STAGING_DIR/runtime/code-server" --strip-components=1
  [ "$("$NODE_BIN" -p 'require(process.argv[1]).version' "$STAGING_DIR/runtime/code-server/package.json")" = "$server_version" ] ||
    die 'bundled code-server version does not match the runtime manifest'
  python3 -B "$REPO_ROOT/scripts/dev/preview/vscode-theme/build_managed.py" \
    --staged-runtime "$STAGING_DIR/runtime/code-server" >"$WORK_DIR/runtime-overlay.json"
  local bundled_node="$STAGING_DIR/runtime/code-server/lib/$node_name"
  [ -f "$bundled_node" ] || die 'missing code-server Node runtime'
  if [ "$native" = true ]; then
    [ "$(env -u NODE_OPTIONS -u NODE_PATH "$bundled_node" --version)" = "v$node_version" ] || die 'bundled Node version mismatch'
  fi
  curl -q --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --output "$WORK_DIR/node-LICENSE" "$node_license_url"
  [ "$(sha256_of "$WORK_DIR/node-LICENSE")" = "$node_license_sha" ] || die 'Node license SHA256 mismatch'
  cp "$WORK_DIR/node-LICENSE" "$STAGING_DIR/runtime/localagent/LICENSE.node"
  mkdir "$WORK_DIR/bridge"
  cp "$BRIDGE/package.json" "$BRIDGE/package-lock.json" "$BRIDGE/"*.mjs "$WORK_DIR/bridge/"
  (cd "$WORK_DIR/bridge" && npm ci --ignore-scripts --no-audit --no-fund && npm run build)
  [ -s "$WORK_DIR/bridge/dist/bridge.mjs" ] || die 'LocalAgent build did not produce a bundle'
  cp "$WORK_DIR/bridge/dist/bridge.mjs" "$STAGING_DIR/runtime/localagent/bridge.mjs"
  cp "$WORK_DIR/bridge/dist/bottega.cjs" "$STAGING_DIR/runtime/localagent/bottega.cjs"
  cp "$WORK_DIR/$bin_name" "$STAGING_DIR/$bin_name"
  cp -R "$EXTENSION/." "$STAGING_DIR/ide-extension/"
  find "$STAGING_DIR/ide-extension" -type f -name '*.test.cjs' -delete
  cp "$REPO_ROOT/LICENSE" "$STAGING_DIR/LICENSE"
  cp "$THIRD_PARTY_NOTICES" "$STAGING_DIR/THIRD_PARTY_NOTICES"
  "$NODE_BIN" -e 'const fs=require("node:fs");const manifest=JSON.parse(fs.readFileSync(process.argv[1],"utf8"));const key=process.argv[2];fs.writeFileSync(process.argv[3],JSON.stringify({daemonVersion:process.argv[4],codeServerVersion:manifest.codeServerVersion,codeServer:{[key]:manifest.codeServer[key]},localAgentNode:manifest.localAgentNode},null,2)+"\n")' "$MANIFEST" "$release_key" "$STAGING_DIR/runtime-manifest.json" "$version"
  (cd "$STAGING_DIR" && tar --sort=name --mtime="@$epoch" --owner=0 --group=0 --numeric-owner -czf "$WORK_DIR/$artifact" .)
  local digest
  digest=$(sha256_of "$WORK_DIR/$artifact")
  printf '%s  %s\n' "$digest" "$artifact" >"$WORK_DIR/$checksum"
  "$NODE_BIN" - "$WORK_DIR/$metadata" "$WORK_DIR/runtime-overlay.json" "$STAGING_DIR/runtime-manifest.json" \
    "$tag" "$commit" "$epoch" "$version" "$os" "$arch" "$bin_name" \
    "$server_version" "$runtime_sha" "$artifact" "$digest" <<'NODE'
const fs = require('node:fs')
const [output, overlay, manifest, tag, commit, epoch, projectVersion, os, arch, entrypoint,
  codeServerVersion, codeServerUpstreamSha256, artifact, artifactSha256] = process.argv.slice(2)
const runtimeOverlay = JSON.parse(fs.readFileSync(overlay, 'utf8'))
fs.writeFileSync(output, JSON.stringify({
  tag, commit, sourceDateEpoch: Number(epoch), projectVersion, os, arch, entrypoint,
  codeServerVersion, codeServerUpstreamSha256, runtimeOverlay,
  localAgentNode: JSON.parse(fs.readFileSync(manifest, 'utf8')).localAgentNode, artifact, artifactSha256,
}, null, 2) + '\n')
NODE
  local output="$RELEASE_ROOT/$release_key"
  rm -rf -- "$output"
  mkdir -p "$output"
  cp "$WORK_DIR/$artifact" "$WORK_DIR/$checksum" "$WORK_DIR/$metadata" "$output/"
  cp "$REPO_ROOT/LICENSE" "$output/LICENSE"
  cp "$THIRD_PARTY_NOTICES" "$output/THIRD_PARTY_NOTICES"
  echo "staged the daemon release $tag for $release_key (commit $commit)"
}
main "$@"
