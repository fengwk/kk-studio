#!/usr/bin/env bash
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
image=${L1_IMAGE:-my-cc-env/dev:latest}
browser=${L1_CHROMIUM:-$HOME/.cache/ms-playwright/chromium_headless_shell-1234/chrome-headless-shell-linux64/chrome-headless-shell}
[[ $(uname -s)-$(uname -m) = Linux-x86_64 && -x $browser ]] || {
  echo '需要 Linux x86_64 与已安装的 Chromium Headless Shell（L1_CHROMIUM 指向其可执行文件）' >&2; exit 1;
}
browser=$(realpath -- "$browser")
if [[ -n ${DOCKER_CONTEXT:-} || -z ${DOCKER_HOST:-} ]]; then
  endpoint=$(docker context inspect --format '{{.Endpoints.docker.Host}}')
else
  endpoint=$DOCKER_HOST
fi
[[ $endpoint = unix:///* ]] || { echo '拒绝连接非本机 Unix socket Docker endpoint' >&2; exit 1; }
unset DOCKER_CONTEXT DOCKER_HOST
docker() { command docker --host "$endpoint" "$@"; }
docker image inspect "$image" >/dev/null  # Never pull an image for this probe.

tmp=$(mktemp -d /tmp/l1-lan-probe.XXXXXXXX)
name=${tmp##*/}
reports="$root/reports/l1-lan-probe/$name"
network_created=false
container_created=false
cleanup() {
  local rc=$? containers networks ok=true
  trap - EXIT
  if $container_created; then docker rm -f "$name" >/dev/null || ok=false; fi
  if $network_created; then docker network rm "$name" >/dev/null || ok=false; fi
  mkdir -p "$reports" || ok=false
  if [[ -d $tmp/reports ]]; then cp -a "$tmp/reports/." "$reports/" || ok=false; fi
  rm -rf -- "$tmp" || ok=false
  containers=$(docker ps -a --format '{{.Names}}') || ok=false
  networks=$(docker network ls --format '{{.Name}}') || ok=false
  if [[ -e $tmp ]] || grep -Fxq -- "$name" <<<"$containers" || grep -Fxq -- "$name" <<<"$networks"; then ok=false; fi
  printf 'run=%s\ncontainer=%s\nnetwork=%s\nworkdir=%s\nrunner_exit=%s\ncleanup_verified=%s\n' \
    "$name" "$name" "$name" "$tmp" "$rc" "$ok" | tee "$reports/cleanup.txt"
  $ok || exit 1
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -p "$tmp/reports" "$tmp/probe" "$tmp/code-server"
cp "$here"/{go.mod,go.sum,server.go} "$tmp/probe/"
cp "$here"/{browser.cjs,ide.cjs,in-container.sh} "$tmp/"

manifest="$root/environment/runtime-manifest.json"
read -r url sha < <(node -e 'const m = require(process.argv[1]).codeServer["linux-amd64"]; console.log(m.url, m.sha256)' "$manifest")
[[ $url = https://github.com/* && $sha =~ ^[a-f0-9]{64}$ ]]
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --max-time 300 \
  -o "$tmp/code-server.tar.gz" "$url"
printf '%s  %s\n' "$sha" "$tmp/code-server.tar.gz" | sha256sum --check | tee "$tmp/reports/release-verification.txt"
printf 'source=%s\nsha256=%s\n' "$url" "$sha" >> "$tmp/reports/release-verification.txt"
tar -xzf "$tmp/code-server.tar.gz" --strip-components=1 -C "$tmp/code-server"
rm "$tmp/code-server.tar.gz"
PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1 npm install --prefix "$tmp" --cache "$tmp/npm-cache" \
  --ignore-scripts --no-audit --no-fund --no-update-notifier --no-save --package-lock=false playwright@1.62.1 @noble/hashes@2.4.0

# The only non-npm dependencies are already in the local Go cache; do not fetch them.
export GOENV=off GOWORK=off GOTOOLCHAIN=local GOPROXY=off GOSUMDB=off GOCACHE="$tmp/go-cache" CGO_ENABLED=0
go -C "$tmp/probe" mod edit "-replace=github.com/fengwk/kk-studio/environment=$root/environment"
go -C "$tmp/probe" build -mod=mod -o "$tmp/probe-server" .
rm -rf -- "$tmp/go-cache" "$tmp/npm-cache"

docker network create --driver bridge --internal "$name" >/dev/null
network_created=true
docker create --pull never --init --name "$name" --network "$name" --dns 127.0.0.1 \
  --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
  --pids-limit 512 --memory 3g --cpus 3 --shm-size 256m --read-only --tmpfs /tmp:rw,exec,nosuid,nodev,size=256m \
  --mount "type=bind,src=$tmp,dst=/work" --mount "type=bind,src=$(dirname -- "$browser"),dst=/chromium,readonly" \
  --entrypoint /bin/bash -e "L1_CHROMIUM=/chromium/$(basename -- "$browser")" "$image" /work/in-container.sh >/dev/null
container_created=true
{
  docker network inspect --format 'driver={{.Driver}} internal={{.Internal}}' "$name"
  docker inspect --format 'ports={{json .HostConfig.PortBindings}} dns={{json .HostConfig.Dns}}' "$name"
} > "$tmp/reports/isolation.txt"
docker start -a "$name"
exit "$(docker inspect --format '{{.State.ExitCode}}' "$name")"
