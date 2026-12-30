#!/usr/bin/env bash
# Install an older Linux/amd64 archive and update it to a newer one via the local Z0 lifecycle.
set -euo pipefail
export LC_ALL=C

fail() { echo "ERROR: $*" >&2; exit 1; }
usage() {
  cat <<'EOF'
Usage: scripts/daemon/smoke-candidate.sh <old-candidate.tar.gz> <new-candidate.tar.gz>

Inputs must be Linux/amd64 release archives of two different versions with adjacent .sha256
files: the older version is installed first, then updated to the newer version. Archive
inspection and A1 execution use temporary containers. The host orchestrates the existing Z0
reliability stack for trusted HTTPS bind and authenticated READY checks. Install/update use the
real installer, checked archives, actual kk-cli and a temporary systemctl shim; A1 runs against
the installed Node and bridge after READY. No host HOME or Docker socket is mounted into tested
containers.

Requires Linux/amd64, local Docker/Compose v2, curl, Node, OpenSSL, JDK 21 keytool, and the Z0
images z0-distributed-stack-app:local and z0-distributed-stack-daemon:entrypoint. Set JAVA_HOME
if JDK 21 is not at /usr/local/opt/jdk21.
Set KK_LOCALAGENT_TEST_BINARY to the Linux/amd64 binary from CGO_ENABLED=0 go test -c
./internal/localagent (run from environment/ in a build container).
EOF
}

if [ "$#" -eq 1 ] && { [ "$1" = -h ] || [ "$1" = --help ]; }; then usage; exit 0; fi
[ "$#" -eq 2 ] || { usage >&2; exit 2; }
for command in docker node openssl curl; do command -v "$command" >/dev/null || fail "missing command: $command"; done
[ -x "${JAVA_HOME:-/usr/local/opt/jdk21}/bin/keytool" ] || fail 'set JAVA_HOME to JDK 21 (keytool is required by the Z0 TLS fixture)'
[ "$(uname -s)" = Linux ] || fail 'candidate smoke requires a Linux host'
case "$(uname -m)" in x86_64|amd64) ;; *) fail 'candidate smoke requires an amd64 host' ;; esac
docker compose version >/dev/null || fail 'Docker Compose v2 is required'

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
REPO_ROOT=$(cd "$SCRIPT_DIR/../.." && pwd -P)
ARCHIVE_A=$(cd "$(dirname "$1")" && pwd -P)/$(basename "$1")
ARCHIVE_B=$(cd "$(dirname "$2")" && pwd -P)/$(basename "$2")
ASSET_A=${ARCHIVE_A##*/}
ASSET_B=${ARCHIVE_B##*/}
[[ $ASSET_A =~ ^kk-cli-v([0-9A-Za-z._+-]+)-linux-amd64\.tar\.gz$ ]] || fail "expected kk-cli-v<version>-linux-amd64.tar.gz: $ASSET_A"
VERSION_A=${BASH_REMATCH[1]}
[[ $ASSET_B =~ ^kk-cli-v([0-9A-Za-z._+-]+)-linux-amd64\.tar\.gz$ ]] || fail "expected kk-cli-v<version>-linux-amd64.tar.gz: $ASSET_B"
VERSION_B=${BASH_REMATCH[1]}
[ "$VERSION_A" != "$VERSION_B" ] || fail 'the two candidates must have different versions (older first, newer second)'
[ -s "$ARCHIVE_A" ] && [ -s "$ARCHIVE_B" ] || fail 'a candidate archive is missing or empty'
[ -s "$ARCHIVE_A.sha256" ] && [ -s "$ARCHIVE_B.sha256" ] || fail 'an adjacent candidate SHA256 file is missing'

A1_TEST=${KK_LOCALAGENT_TEST_BINARY:-}
[ -x "$A1_TEST" ] || fail 'set KK_LOCALAGENT_TEST_BINARY to the compiled Linux A1 test'
A1_TEST=$(realpath "$A1_TEST")
for image in z0-distributed-stack-app:local z0-distributed-stack-daemon:entrypoint; do
  docker image inspect "$image" >/dev/null 2>&1 || fail "required local image unavailable: $image"
done

euid=$(id -u)
random=$(od -An -N4 -tx1 /dev/urandom | tr -d ' \n')
PROJECT="x2a-candidate-${euid}-$$-$random"
IMAGE="kk-cli-x2a-candidate:$euid-$$-$random"
RUNNER="x2a-candidate-runner-$euid-$$-$random"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/x2a-candidate.XXXXXXXX")
chmod 0755 "$WORK"
mkdir -m 0755 "$WORK/candidates" "$WORK/candidates/a" "$WORK/candidates/b" "$WORK/ca" "$WORK/build" "$WORK/shims"
cp "$ARCHIVE_A" "$WORK/candidates/a/$ASSET_A"
cp "$ARCHIVE_A.sha256" "$WORK/candidates/a/$ASSET_A.sha256"
cp "$ARCHIVE_B" "$WORK/candidates/b/$ASSET_B"
cp "$ARCHIVE_B.sha256" "$WORK/candidates/b/$ASSET_B.sha256"
chmod 0644 "$WORK/candidates/a/"* "$WORK/candidates/b/"*
TLS_DIR="$WORK/kk-studio-tls-$euid-$PROJECT"
RUNNER_STARTED=false
STACK_ATTEMPTED=false
IMAGE_BUILT=false

cleanup() {
  local status=$?
  trap - EXIT
  if [ "$RUNNER_STARTED" = true ]; then
    if [ "$status" -ne 0 ]; then
      docker exec "$RUNNER" tail -n 30 /tmp/x2a-candidate-manager/daemon.log >&2 || true
    fi
    docker rm -f "$RUNNER" >/dev/null 2>&1 || true
  fi
  if [ "$STACK_ATTEMPTED" = true ]; then
    TMPDIR="$WORK" RELIABILITY_PROJECT_NAME="$PROJECT" \
      RELIABILITY_APP_IMAGE=z0-distributed-stack-app:local \
      RELIABILITY_DAEMON_IMAGE="$IMAGE" \
      bash "$REPO_ROOT/scripts/dev/verify/reliability/stack.sh" down --volumes >/dev/null 2>&1 || true
  fi
  if [ "$IMAGE_BUILT" = true ]; then docker image rm -f "$IMAGE" >/dev/null 2>&1 || true; fi
  rm -rf -- "$WORK"
  return "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Verify checksums, archive structure, candidate versions and a changed installed member inside
# the isolated daemon image. No candidate executable or archive is run/extracted on the host.
validation=$(docker run --rm --network none --tmpfs /tmp:rw,exec,nosuid,size=2g \
  --mount "type=bind,source=$WORK/candidates,target=/candidate,readonly" \
  --mount "type=bind,source=$SCRIPT_DIR,target=/scripts/daemon,readonly" \
  --env HOME=/tmp/empty-home --entrypoint /bin/bash z0-distributed-stack-daemon:entrypoint -c '
set -euo pipefail
mkdir -p /tmp/empty-home /tmp/a /tmp/b
for entry in "a:$1" "b:$2"; do
  side=${entry%%:*}
  archive=/candidate/$side/${entry#*:}
  name=${archive##*/}
  read -r digest checksum_name _ <"$archive.sha256"
  case "$checksum_name" in \**) checksum_name=${checksum_name#?} ;; esac
  [[ $digest =~ ^[0-9a-fA-F]{64}$ && $checksum_name = "$name" ]]
  actual=$(sha256sum "$archive")
  [ "${actual%% *}" = "${digest,,}" ]
  bash /scripts/daemon/smoke-archive.sh "$archive"
  tar -xzf "$archive" -C "/tmp/$side"
done
[ "$(sha256sum "/candidate/a/$1" | cut -d" " -f1)" != "$(sha256sum "/candidate/b/$2" | cut -d" " -f1)" ]
if cmp -s /tmp/a/kk-cli /tmp/b/kk-cli; then
  member=
  while IFS= read -r -d "" file; do
    relative=${file#/tmp/a/}
    [ "$relative" = kk-cli ] && continue
    [ -f "/tmp/b/$relative" ] || continue
    if ! cmp -s "$file" "/tmp/b/$relative"; then member=$relative; break; fi
  done < <(find /tmp/a -type f -print0)
  [ -n "$member" ] || { echo "ERROR: archives differ only in non-installed metadata" >&2; exit 1; }
else
  member=kk-cli
fi
[[ $member =~ ^[A-Za-z0-9._/-]+$ ]] || { echo "ERROR: cannot safely address differing member" >&2; exit 1; }
member_sha=$(sha256sum "/tmp/b/$member"); member_sha=${member_sha%% *}
printf "DISTINCT_MEMBER=%s\nDISTINCT_SHA256=%s\n" "$member" "$member_sha"
' _ "$ASSET_A" "$ASSET_B")
DISTINCT_MEMBER=$(printf '%s\n' "$validation" | awk -F= '/^DISTINCT_MEMBER=/ {print $2}' | tail -n 1)
DISTINCT_SHA256=$(printf '%s\n' "$validation" | awk -F= '/^DISTINCT_SHA256=/ {print $2}' | tail -n 1)
[[ $DISTINCT_MEMBER =~ ^[A-Za-z0-9._/-]+$ && $DISTINCT_SHA256 =~ ^[0-9a-f]{64}$ ]] || fail 'archive validation did not report a differing installed member'
printf '%s\n' "$validation"

# Build a temporary Z0-compatible image carrying candidate A for native trusted bind/bootstrap.
cp "$WORK/candidates/a/$ASSET_A" "$WORK/build/candidate.tar.gz"
cat >"$WORK/build/Dockerfile" <<'EOF'
FROM z0-distributed-stack-daemon:entrypoint
USER root
COPY candidate.tar.gz /tmp/x2a-candidate.tar.gz
RUN mkdir -p /tmp/x2a-payload /opt/kk-studio/daemon /run/kk-studio-ca \
 && tar -xzf /tmp/x2a-candidate.tar.gz -C /tmp/x2a-payload \
 && rm -rf /opt/kk-studio/daemon/* \
 && cp -a /tmp/x2a-payload/. /opt/kk-studio/daemon/ \
 && chown -R 10001:10001 /opt/kk-studio/daemon \
 && rm -rf /tmp/x2a-payload /tmp/x2a-candidate.tar.gz \
 && test -x /opt/kk-studio/daemon/kk-cli
USER 10001:10001
EOF
docker build --tag "$IMAGE" "$WORK/build"
IMAGE_BUILT=true

cat >"$WORK/shims/curl" <<'SH'
#!/bin/bash
set -euo pipefail
output= url=
while [ "$#" -gt 0 ]; do
  case "$1" in
    --output) [ "$#" -ge 2 ] || exit 22; output=$2; shift 2 ;;
    --output=*) output=${1#*=}; shift ;;
    https://github.com/fengwk/kk-studio/releases/download/*) url=$1; shift ;;
    *) shift ;;
  esac
done
[ -n "$output" ] && [ -n "$url" ] || { echo 'candidate curl shim rejected unexpected invocation' >&2; exit 22; }
asset=${url##*/}
[[ $asset = kk-cli-v*"-linux-amd64.tar.gz" || $asset = kk-cli-v*"-linux-amd64.tar.gz.sha256" ]] || { echo 'candidate curl shim rejected non-candidate asset' >&2; exit 22; }
choice_file=/tmp/x2a-candidate-download-choice
choice=$(cat "$choice_file" 2>/dev/null || printf '0')
case "$asset" in *.sha256) ;; *) choice=$((choice+1)); printf '%s' "$choice" >"$choice_file" ;; esac
case $choice in
  1) side=a ;;
  2) side=b ;;
  *) echo 'unexpected candidate download sequence' >&2; exit 22 ;;
esac
archive=$(printf '%s\n' /candidate/$side/*.tar.gz)
base=${archive##*/}
[ -f "$archive" ] || { echo 'candidate archive missing for this side' >&2; exit 22; }
case "$asset" in
  "$base") cp "$archive" "$output" ;;
  "$base.sha256") cp "$archive.sha256" "$output" ;;
  *) echo 'candidate curl shim rejected an unexpected asset for this step' >&2; exit 22 ;;
esac
SH
cat >"$WORK/shims/systemctl" <<'SH'
#!/bin/bash
set -euo pipefail
args=("$@")
joined="$*"
state=/tmp/x2a-candidate-manager
pidfile=$state/daemon.pid
mkdir -p "$state"
if [[ $joined == *show-environment* ]]; then exit 0; fi
if [[ $joined == *'show --property=FragmentPath --value'* ]]; then
  service=${args[${#args[@]}-1]}
  unit="$HOME/.config/systemd/user/$service"
  [ -f "$unit" ] && printf '%s\n' "$unit"
  exit 0
fi
if [[ $joined == *'show '*' --property=MainPID --value' ]]; then
  if [ -s "$pidfile" ] && kill -0 "$(cat "$pidfile")" 2>/dev/null; then cat "$pidfile"; else printf '0\n'; fi
  exit 0
fi
action=
for arg in "${args[@]}"; do
  case $arg in daemon-reload|enable|reset-failed|restart|start|stop|is-active|status|disable) action=$arg ;; esac
done
service=${args[${#args[@]}-1]}
stop_daemon() {
  [ -s "$pidfile" ] || return 0
  local pid i
  pid=$(cat "$pidfile")
  kill -TERM "$pid" 2>/dev/null || true
  for ((i=0; i<300; i++)); do
    kill -0 "$pid" 2>/dev/null || break
    sleep 0.1
  done
  if kill -0 "$pid" 2>/dev/null; then echo 'managed daemon did not stop' >&2; exit 1; fi
  rm -f "$pidfile"
}
case $action in
  daemon-reload|enable|reset-failed|disable|status) exit 0 ;;
  is-active) [ -s "$pidfile" ] && kill -0 "$(cat "$pidfile")" 2>/dev/null ;;
  stop) stop_daemon ;;
  restart|start)
    stop_daemon
    starts_file=$state/start-count
    starts=$(cat "$starts_file" 2>/dev/null || printf '0')
    if [ "$starts" -gt 0 ]; then
      # Start the replacement only once the caller has observed the old session go offline.
      for ((i=0; i<180; i++)); do
        [ ! -f "$state/restart-permitted" ] || break
        sleep 1
      done
      [ -f "$state/restart-permitted" ] || exit 1
    fi
    printf '%s' "$((starts+1))" >"$starts_file"
    [[ $service =~ ^kk-cli-([0-9a-f-]{36}\.[1-9][0-9]{0,18})\.service$ ]] || exit 1
    selector=${BASH_REMATCH[1]}
    root="$HOME/.kk-studio/environments/$selector"
    # Unlike this shim, a real service manager does not inherit the installer's lock pipe.
    nohup "$root/managed-launcher.sh" "$root" "$selector" >>"$state/daemon.log" 2>&1 </dev/null 9>&- &
    echo "$!" >"$pidfile"
    sleep 0.2
    kill -0 "$(cat "$pidfile")" 2>/dev/null
    ;;
  *) echo "unexpected systemctl command: $joined" >&2; exit 1 ;;
esac
SH
chmod 0755 "$WORK/shims/curl" "$WORK/shims/systemctl"

# Run the existing Z0 script with its native compose file, TLS paths and trusted bind protocol.
export TMPDIR="$WORK"
export RELIABILITY_PROJECT_NAME="$PROJECT"
export RELIABILITY_APP_IMAGE=z0-distributed-stack-app:local
export RELIABILITY_DAEMON_IMAGE="$IMAGE"
read -r RELIABILITY_APP_PORT RELIABILITY_MINIO_PORT RELIABILITY_INGRESS_PORT < <(node --input-type=module -e '
  import net from "node:net";
  const servers = [];
  for (let index = 0; index < 3; index += 1) {
    const server = net.createServer();
    await new Promise((resolve, reject) => server.once("error", reject).listen(0, "127.0.0.1", resolve));
    servers.push(server);
  }
  console.log(servers.map((server) => server.address().port).join(" "));
  await Promise.all(servers.map((server) => new Promise((resolve) => server.close(resolve))));
')
export RELIABILITY_APP_PORT RELIABILITY_MINIO_PORT RELIABILITY_INGRESS_PORT
export RELIABILITY_ENV_NAME="x2a-$euid-$random"
STACK_ATTEMPTED=true
bash "$REPO_ROOT/scripts/dev/verify/reliability/stack.sh" up --skip-build
export STACK_TLS_DIR="$TLS_DIR"
cp "$TLS_DIR/ca.crt" "$WORK/ca/ca.crt"
chmod 0644 "$WORK/ca/ca.crt"

compose=(docker compose --project-name "$PROJECT" --profile reliability --file "$REPO_ROOT/deploy/test/compose.yaml")
# The loop intentionally expands only inside the daemon container.
# shellcheck disable=SC2016
daemon_selector=$("${compose[@]}" exec -T daemon bash -c 'for p in /workspace/.kk-studio/environments/*; do if [ -d "$p" ]; then basename "$p"; fi; done' | tr -d '\r') || fail 'cannot read the bound environment selector from the Z0 daemon container'
[[ $daemon_selector =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.[1-9][0-9]{0,18}$ ]] || fail 'Z0 did not create exactly one bound environment selector'
environment_id=${daemon_selector#*.}
[[ ${#environment_id} -lt 19 || $environment_id < 9223372036854775808 ]] || fail 'environment number exceeds int64'
app_origin="http://127.0.0.1:$RELIABILITY_APP_PORT"
api_cookie=$(node --input-type=module -e '
  const { loginStudio } = await import(process.argv[1]);
  process.stdout.write(await loginStudio(process.argv[2]));
' "$REPO_ROOT/scripts/dev/verify/e2e/lib/http.mjs" "$app_origin")
api_selector=$(printf 'Cookie: %s\n' "$api_cookie" | curl -fsS -H @- "$app_origin/api/auth/deployment" \
  | node "$REPO_ROOT/scripts/dev/verify/e2e/lib/json-probe.mjs" environment-selector "$environment_id")
[ "$daemon_selector" = "$api_selector" ] || fail 'bound card is not scoped to the Z0 deployment'
"${compose[@]}" stop daemon >/dev/null

workspace_volume="${PROJECT}_daemon-workspace"
network="${PROJECT}_reliability"
docker volume inspect "$workspace_volume" >/dev/null || fail 'Z0 daemon workspace volume was not created'
docker network inspect "$network" >/dev/null || fail 'Z0 reliability network was not created'

# The runner sees the temporary card volume and only the inputs required by the installer
# and the A1 fake-CLI test. It has no Docker socket.
docker run --detach --init --name "$RUNNER" --network "$network" \
  --mount "type=volume,source=$workspace_volume,target=/workspace" \
  --mount "type=bind,source=$WORK/candidates,target=/candidate,readonly" \
  --mount "type=bind,source=$WORK/shims,target=/candidate-shims,readonly" \
  --mount "type=bind,source=$SCRIPT_DIR,target=/source/scripts/daemon,readonly" \
  --mount "type=bind,source=$REPO_ROOT/environment/localagent-bridge/fake-claude.mjs,target=/source/environment/localagent-bridge/fake-claude.mjs,readonly" \
  --mount "type=bind,source=$A1_TEST,target=/a1.test,readonly" \
  --mount "type=bind,source=$WORK/ca,target=/run/kk-studio-ca,readonly" \
  --tmpfs /tmp:rw,exec,nosuid,size=2g \
  --env HOME=/workspace --env PATH=/candidate-shims:/usr/local/bin:/usr/bin:/bin \
  --env SSL_CERT_FILE=/run/kk-studio-ca/ca.crt --env SSL_CERT_DIR=/run/kk-studio-ca \
  --entrypoint /bin/bash z0-distributed-stack-daemon:entrypoint -c 'sleep infinity' >/dev/null
RUNNER_STARTED=true

environment_state() {
  # The Node source is intentionally literal; the environment identity is passed as argv.
  # shellcheck disable=SC2016
  printf 'Cookie: %s\n' "$api_cookie" | curl -fsS -H @- "$app_origin/api/platform/environments/$environment_id" \
    | node -e '
      const item = JSON.parse(require("node:fs").readFileSync(0, "utf8"));
      if (item?.id !== process.argv[1] || item.name !== process.argv[2]
          || !["OFFLINE", "CONNECTING", "READY"].includes(item.status)) process.exit(2);
      process.stdout.write(`${item.status} ${item.daemonVersion ?? "-"}\n`);
    ' "$environment_id" "$RELIABILITY_ENV_NAME"
}
wait_ready() {
  local version=$1 attempt state
  for ((attempt=0; attempt<180; attempt++)); do
    state=$(environment_state 2>/dev/null) || state=unknown
    if [ "$state" = "READY $version" ]; then printf 'READY verified: %s (%s)\n' "$RELIABILITY_ENV_NAME" "$version"; return 0; fi
    sleep 1
  done
  fail "Environment did not reach READY on version $version: $RELIABILITY_ENV_NAME"
}
wait_not_ready() {
  local attempt state
  for ((attempt=0; attempt<180; attempt++)); do
    state=$(environment_state 2>/dev/null) || state=unknown
    if [[ $state == OFFLINE\ * || $state == CONNECTING\ * ]]; then printf 'offline transition observed: %s\n' "$state"; return 0; fi
    sleep 1
  done
  fail "Environment remained READY after its daemon was stopped: $RELIABILITY_ENV_NAME"
}

card_dir="/workspace/.kk-studio/environments/$daemon_selector"
wait_not_ready

printf '\n==> installer install using candidate A (version %s) and the real packaged kk-cli\n' "$VERSION_A"
printf '%s\n' "$api_cookie" \
  | node "$REPO_ROOT/scripts/dev/verify/e2e/lib/issue-bind-code.mjs" --studio "$app_origin" --environment-id "$environment_id" \
  | docker exec -i --user 10001:10001 "$RUNNER" /bin/bash -c '
    IFS= read -r KK_STUDIO_BIND_CODE || exit 1
    export KK_STUDIO_BIND_CODE
    exec /source/scripts/daemon/install.sh install --env "$1" --version "$2" --studio https://daemon-ingress:8443
  ' _ "$daemon_selector" "$VERSION_A"
wait_ready "$VERSION_A"
[ "$(docker exec --user 10001:10001 "$RUNNER" "$card_dir/lib/kk-cli" --version)" = "kk-cli $VERSION_A" ] || fail 'installed kk-cli version does not match candidate A'
config_before=$(docker exec "$RUNNER" sha256sum "$card_dir/daemon.json" | cut -d' ' -f1)
token_before=$(docker exec "$RUNNER" sha256sum "$card_dir/daemon.token" | cut -d' ' -f1)
# Execute A1 only after READY, using Node and bridge from the installed lib.
installed_node="$card_dir/lib/runtime/code-server/lib/node"
installed_bridge="$card_dir/lib/runtime/localagent/bridge.mjs"
docker exec --user 0 "$RUNNER" mkdir -p /source/environment/internal/localagent
docker exec --workdir /source/environment/internal/localagent --user 10001:10001 \
  --env KK_LOCALAGENT_TEST_NODE="$installed_node" \
  --env KK_LOCALAGENT_TEST_BUNDLE="$installed_bridge" "$RUNNER" \
  /a1.test -test.run='^TestNodeBridgeIntegration$' -test.count=1 -test.v \
  | tee "$WORK/a1-test.log"
grep -q '^--- PASS: TestNodeBridgeIntegration' "$WORK/a1-test.log" || fail 'A1 integration test did not report PASS'

printf '\n==> installer update to candidate B (version %s)\n' "$VERSION_B"
docker exec --user 10001:10001 "$RUNNER" /bin/bash /source/scripts/daemon/install.sh update --env "$daemon_selector" --version "$VERSION_B" >"$WORK/update.log" 2>&1 &
update_pid=$!
wait_not_ready
docker exec --user 10001:10001 "$RUNNER" touch /tmp/x2a-candidate-manager/restart-permitted
wait "$update_pid" || { cat "$WORK/update.log" >&2; fail 'installer update failed'; }
installed_digest=$(docker exec "$RUNNER" sha256sum "$card_dir/lib/$DISTINCT_MEMBER" | cut -d' ' -f1)
[ "$installed_digest" = "$DISTINCT_SHA256" ] || fail "updated distinct member does not match candidate B: $DISTINCT_MEMBER"
wait_ready "$VERSION_B"

printf '\n==> installer uninstall while preserving bound-card persistence\n'
docker exec --user 10001:10001 "$RUNNER" /bin/bash /source/scripts/daemon/install.sh uninstall --env "$daemon_selector"
[ "$(docker exec "$RUNNER" sha256sum "$card_dir/daemon.json" | cut -d' ' -f1)" = "$config_before" ] || fail 'uninstall changed bound card configuration'
[ "$(docker exec "$RUNNER" sha256sum "$card_dir/daemon.token" | cut -d' ' -f1)" = "$token_before" ] || fail 'uninstall changed bound card credential'
docker exec "$RUNNER" test ! -e "$card_dir/lib" || fail 'uninstall left the managed program directory'
printf '\nCandidate smoke completed: %s -> %s, archives verified and installed member %s changed.\n' "$VERSION_A" "$VERSION_B" "$DISTINCT_MEMBER"
