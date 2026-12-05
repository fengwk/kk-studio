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
  *) printf '%s\n' 'Unsupported kk-cli architecture.' >&2; exit 1 ;;
esac
ASSET="kk-cli-v${VERSION}-${RELEASE_OS}-${RELEASE_ARCH}.tar.gz"
stage="$(mktemp -d)"
install_tmp=
link_tmp=
cleanup() {
  if [ -n "$install_tmp" ]; then rm -rf -- "$install_tmp"; fi
  if [ -n "$link_tmp" ]; then rm -f -- "$link_tmp"; fi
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
grep -Fxq './kk-cli' "$stage/archive.list" || {
  printf '%s\n' 'Release archive has no kk-cli executable.' >&2
  exit 1
}
grep -Fxq './runtime/code-server/out/node/entry.js' "$stage/archive.list" || {
  printf '%s\n' 'Release archive has no adjacent code-server runtime.' >&2
  exit 1
}
install_root="$HOME/.local/lib/kk-cli"
bin_dir="$HOME/.local/bin"
for protected in "$HOME/.local" "$HOME/.local/lib" "$install_root" "$bin_dir"; do
  [ ! -L "$protected" ] || { printf '%s\n' 'Refusing a symbolic-link binary installation directory.' >&2; exit 1; }
done
mkdir -p "$install_root" "$bin_dir"
install_dir="$install_root/$VERSION"
[ ! -e "$install_dir" ] && [ ! -L "$install_dir" ] || {
  printf '%s\n' 'Refusing to replace an existing kk-cli distribution.' >&2
  exit 1
}
install_tmp="$(mktemp -d "$install_root/.${VERSION}.XXXXXXXX")"
tar -xzf "$stage/release.tar.gz" -C "$install_tmp"
chmod 700 "$install_tmp/kk-cli"
[ "$("$install_tmp/kk-cli" --version)" = "kk-cli $VERSION" ] || {
  printf '%s\n' 'Downloaded kk-cli version does not match the selected release.' >&2
  exit 1
}
mv -- "$install_tmp" "$install_dir"
install_tmp=
link="$bin_dir/kk-cli"
if [ -e "$link" ] || [ -L "$link" ]; then
  [ ! -d "$link" ] || { printf '%s\n' 'Refusing to replace a directory at the kk-cli PATH entry.' >&2; exit 1; }
fi
link_tmp="$(mktemp "$bin_dir/.kk-cli.XXXXXXXX")"
rm -f -- "$link_tmp"
ln -s "$install_dir/kk-cli" "$link_tmp"
mv -f -- "$link_tmp" "$link"
link_tmp=
printf 'kk-cli distribution installed at %s. No configuration, token, or service was created.\n' "$install_dir"
case ":${PATH:-}:" in
  *":$bin_dir:"*) ;;
  *) printf 'Add %s to PATH before binding if it is not already configured.\n' "$bin_dir" ;;
esac
@@BIND_COMMAND@@
KK_STUDIO_BINARY_INSTALL
