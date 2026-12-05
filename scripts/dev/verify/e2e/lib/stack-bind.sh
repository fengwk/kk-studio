# Disposable Compose TLS and native kk-cli binding. Callers own the project lifecycle.
_STACK_BIND_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

stack_check_local_docker() {
  local endpoint
  if [ -n "${DOCKER_CONTEXT:-}" ] || [ -z "${DOCKER_HOST:-}" ]; then
    endpoint=$(docker context inspect --format '{{.Endpoints.docker.Host}}') || die 'cannot resolve Docker context'
  else
    endpoint=$DOCKER_HOST
  fi
  case "$endpoint" in
    unix://*) ;;
    *) die 'disposable Studio stacks require a local Docker Unix socket' ;;
  esac
}

stack_tls_path() {
  [[ "$PROJECT_NAME" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || die 'invalid Compose project name'
  export STACK_TLS_DIR="${TMPDIR:-/tmp}/kk-studio-tls-$(id -u)-$PROJECT_NAME"
}

stack_create_tls() {
  stack_tls_path
  command -v openssl >/dev/null || die 'openssl is required'
  local keytool=${JAVA_HOME:-/usr/local/opt/jdk21}/bin/keytool
  [ -x "$keytool" ] || die 'set JAVA_HOME to JDK 21 for the test truststore'
  (umask 077; mkdir "$STACK_TLS_DIR") || die 'TLS directory already exists; tear down the previous run first'
  if ! (
    set -e
    umask 077
    cd "$STACK_TLS_DIR"
    trap 'rm -f ca.key ca.srl server.csr' EXIT
    openssl req -x509 -newkey rsa:2048 -nodes -days 1 -sha256 -subj '/CN=Disposable Studio CA' \
      -addext 'basicConstraints=critical,CA:TRUE' -keyout ca.key -out ca.crt
    openssl req -newkey rsa:2048 -nodes -sha256 -subj '/CN=daemon-ingress' \
      -addext 'subjectAltName=DNS:daemon-ingress,DNS:localhost,IP:127.0.0.1' \
      -addext 'extendedKeyUsage=serverAuth' -keyout server.key -out server.csr
    openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial \
      -copy_extensions copy -days 1 -sha256 -out server.crt &&
    "$keytool" -importcert -noprompt -alias disposable-studio -file ca.crt \
      -keystore truststore.p12 -storetype PKCS12 -storepass changeit &&
    chmod 644 ca.crt server.crt truststore.p12
  ) >/dev/null 2>&1; then
    stack_delete_tls
    die 'could not generate temporary Studio TLS material'
  fi
}

stack_delete_tls() {
  stack_tls_path
  rm -rf -- "$STACK_TLS_DIR"
}

stack_bind_environment() (
  set +x
  set -o pipefail
  local host_origin=$1 service=$2 studio_origin=$3 name=$4 environment_id
  export NODE_EXTRA_CA_CERTS="$STACK_TLS_DIR/ca.crt"
  environment_id=$(node "$_STACK_BIND_DIR/stack-bind.mjs" environment "$host_origin" "$studio_origin" "$name") || exit
  node "$_STACK_BIND_DIR/stack-bind.mjs" code "$host_origin" "$environment_id" |
    compose run -T --rm --no-deps --entrypoint /opt/kk-studio/daemon/kk-cli "$service" \
      daemon bind --studio "$studio_origin" --env "$environment_id" --card-root /workspace/.kk-studio/environments
)
