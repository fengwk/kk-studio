#!/usr/bin/env bash
set -euo pipefail
cd /work
export HOME=/tmp/l1-home XDG_CONFIG_HOME=/tmp/l1-home/config XDG_CACHE_HOME=/tmp/l1-home/cache
export NO_PROXY='*' no_proxy='*' PROBE_UDP=8083
mkdir -p "$XDG_CONFIG_HOME" "$XDG_CACHE_HOME"
# Refuse to start the services unless there is only the private connected route.
[[ -z $(ip -4 route show default) && -z $(ip -6 route show default) ]]
link=$(ip -4 -o addr show scope global)
[[ $(wc -l <<< "$link") = 1 ]]
PROBE_IP=$(awk '{sub(/\/.*/, "", $4); print $4}' <<< "$link")
export PROBE_IP
PROBE_KEY=$(node -p 'require("node:crypto").randomBytes(16).toString("hex")')
export PROBE_KEY
{ ip -brief addr; ip -4 route; ip -6 route; } >> reports/isolation.txt

pids=()
stop() {
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
  for pid in "${pids[@]}"; do wait "$pid" 2>/dev/null || true; done
}
trap stop EXIT
./probe-server > reports/probe-server.log 2>&1 &
pids+=("$!")
./code-server/bin/code-server --version >> reports/release-verification.txt 2>&1
for target in bridge:8081 localhost:8082; do
  label=${target%:*}
  port=${target##*:}
  home="/work/ide-$label"
  mkdir -p "$home/workspace" "$home/data/User" "$home/extensions" "$home/config" "$home/cache"
  printf '# L1 Preview\n\nL1PreviewBody\n' > "$home/workspace/probe.md"
  printf 'L1UniqueSearchMarker\n' > "$home/workspace/search.txt"
  printf '{"terminal.integrated.gpuAcceleration":"off","workbench.startupEditor":"none","security.workspace.trust.enabled":false}\n' > "$home/data/User/settings.json"
  HOME="$home" XDG_CONFIG_HOME="$home/config" XDG_CACHE_HOME="$home/cache" \
    ./code-server/bin/code-server --bind-addr "$PROBE_IP:$port" --auth none --disable-telemetry \
    --disable-update-check --disable-proxy --user-data-dir "$home/data" --extensions-dir "$home/extensions" \
    "$home/workspace" > "reports/ide-$label-server.log" 2>&1 &
  pids+=("$!")
done
for port in 8080 8081 8082; do
  for ((n=0;n<60;n++)); do
    if curl --noproxy '*' --silent --fail --max-time 1 "http://$PROBE_IP:$port/" >/dev/null; then break; fi
    sleep .25
  done
done
ss -H -lntu '( sport = :8080 or sport = :8081 or sport = :8082 or sport = :8083 )' >> reports/isolation.txt
browser_rc=0
node /work/browser.cjs || browser_rc=$?
stop
# The final host-side check also removes the network namespace and its processes.
ss -H -lntu '( sport = :8080 or sport = :8081 or sport = :8082 or sport = :8083 )' > reports/remaining-listeners.txt
trap - EXIT
if (( browser_rc != 0 )); then exit "$browser_rc"; fi
[[ ! -s reports/remaining-listeners.txt ]]
