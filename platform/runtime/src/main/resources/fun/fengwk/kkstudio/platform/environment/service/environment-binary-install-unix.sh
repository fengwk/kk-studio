set +vx
bash <<'KK_STUDIO_BINARY_INSTALL'
set +vx
set -euo pipefail
umask 077
VERSION=@@VERSION@@
RELEASE_OS=@@RELEASE_OS@@
RELEASE_BASE=@@RELEASE_BASE@@
case "$(uname -m)" in
  x86_64|amd64) RELEASE_ARCH=amd64 ;;
  arm64|aarch64) RELEASE_ARCH=arm64 ;;
  *) printf '%s\n' 'Unsupported Daemon architecture.' >&2; exit 1 ;;
esac
ASSET="kk-studio-daemon-v${VERSION}-${RELEASE_OS}-${RELEASE_ARCH}.tar.gz"
stage="$(mktemp -d)"
target_tmp=
cleanup() {
  if [ -n "$target_tmp" ]; then rm -f -- "$target_tmp"; fi
  rm -rf -- "$stage"
}
trap cleanup EXIT
chmod 700 "$stage"
curl -q --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  "$RELEASE_BASE/$ASSET" -o "$stage/release.tar.gz"
curl -q --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  "$RELEASE_BASE/$ASSET.sha256" -o "$stage/release.sha256"
IFS=$' \t' read -r expected checksum_asset < "$stage/release.sha256"
checksum_asset=${checksum_asset#\*}
if [[ ! "$expected" =~ ^[0-9a-fA-F]{64}$ || "$checksum_asset" != "$ASSET" ]]; then
  printf '%s\n' 'Release SHA256 file is invalid.' >&2
  exit 1
fi
if command -v sha256sum >/dev/null 2>&1; then
  actual=$(sha256sum "$stage/release.tar.gz")
else
  actual=$(shasum -a 256 "$stage/release.tar.gz")
fi
actual=${actual%% *}
expected=$(printf '%s' "$expected" | tr 'A-F' 'a-f')
[ "$actual" = "$expected" ] || { printf '%s\n' 'Release SHA256 verification failed.' >&2; exit 1; }
tar -tzf "$stage/release.tar.gz" > "$stage/archive.list"
grep -Fxq './kk-studio-daemon' "$stage/archive.list" || {
  printf '%s\n' 'Release archive has no kk-studio-daemon binary.' >&2
  exit 1
}
tar -xOf "$stage/release.tar.gz" './kk-studio-daemon' > "$stage/kk-studio-daemon"
chmod 700 "$stage/kk-studio-daemon"
[ "$("$stage/kk-studio-daemon" --version)" = "kk-studio-daemon $VERSION" ] || {
  printf '%s\n' 'Downloaded daemon version does not match the selected release.' >&2
  exit 1
}
bin_dir="$HOME/.local/bin"
[ ! -L "$HOME/.local" ] && [ ! -L "$bin_dir" ] || {
  printf '%s\n' 'Refusing a symbolic-link binary installation directory.' >&2
  exit 1
}
mkdir -p "$bin_dir"
[ -d "$bin_dir" ] || { printf '%s\n' 'Cannot create the user binary directory.' >&2; exit 1; }
target="$bin_dir/kk-studio-daemon"
if [ -e "$target" ] || [ -L "$target" ]; then
  [ -f "$target" ] && [ ! -L "$target" ] || {
    printf '%s\n' 'Refusing to replace a non-regular daemon path.' >&2
    exit 1
  }
fi
target_tmp="$(mktemp "$bin_dir/.kk-studio-daemon.XXXXXXXX")"
cp "$stage/kk-studio-daemon" "$target_tmp"
chmod 755 "$target_tmp"
mv -f -- "$target_tmp" "$target"
target_tmp=
printf 'Daemon binary installed at %s. No configuration, token, or service was created.\n' "$target"
case ":${PATH:-}:" in
  *":$bin_dir:"*) ;;
  *) printf 'Add %s to PATH before binding if it is not already configured.\n' "$bin_dir" ;;
esac
@@BIND_COMMAND@@
KK_STUDIO_BINARY_INSTALL
