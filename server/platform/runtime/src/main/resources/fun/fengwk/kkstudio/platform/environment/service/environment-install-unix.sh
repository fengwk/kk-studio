set +vx
bash -s -- "$@" <<'KK_STUDIO_INSTALL'
set +vx
set -euo pipefail
selector=%s
if [[ $# -ne 2 || $1 != --env || $2 != "$selector" ]]; then
  printf 'Card selector mismatch. Copy the command again from Studio.\n' >&2
  exit 1
fi
umask 077
stage="$(mktemp -d)"
trap 'rm -rf -- "$stage"' EXIT
chmod 700 "$stage"
stage="$(cd -- "$stage" && pwd -P)"
curl -q -fsSL %s -o "$stage/install.sh"
bash "$stage/install.sh" %s
KK_STUDIO_INSTALL
