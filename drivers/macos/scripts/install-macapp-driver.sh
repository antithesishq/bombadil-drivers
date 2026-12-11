#!/bin/sh
# Builds bombadil-macos and installs it at <path>, signed with a
# self-signed code signing identity made for this purpose, so that the
# Accessibility permission macOS gives the binary at <path> survives
# reinstalls: macOS ties the permission to the binary's designated
# requirement, which for ad-hoc signed binaries is their exact hash, and
# for this identity is the identifier and certificate.
#
#   install-macapp-driver.sh <path>
#
# The identity lives in its own keychain, created on first use in
# $BOMBADIL_SIGNING_DIR (default ~/Library/Application Support/
# bombadil-swiftui/signing) and kept out of the keychain search list.
set -eu

if [ $# -ne 1 ]; then
  echo "usage: $0 <path>" >&2
  exit 2
fi
dest=$1
root=$(cd "$(dirname "$0")/.." && pwd)
signing=${BOMBADIL_SIGNING_DIR:-"$HOME/Library/Application Support/bombadil-swiftui/signing"}
keychain="$signing/signing.keychain-db"
identity="Bombadil macOS app driver (local)"

tmp=""
dest_tmp=""
cleanup() {
  if [ -n "$tmp" ] && [ -d "$tmp" ]; then
    rm -rf "$tmp"
  fi
  if [ -n "$dest_tmp" ] && [ -e "$dest_tmp" ]; then
    rm -f "$dest_tmp"
  fi
}
trap cleanup EXIT INT TERM HUP

if [ ! -f "$keychain" ]; then
  mkdir -p "$signing"
  chmod 700 "$signing"
  (
    umask 077
    openssl rand -hex 24 >"$signing/password"
  )
  chmod 600 "$signing/password"
  password=$(cat "$signing/password")
  tmp=$(mktemp -d)
  chmod 700 "$tmp"
  openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -subj "/CN=$identity" \
    -addext "extendedKeyUsage=critical,codeSigning" -addext "keyUsage=critical,digitalSignature" \
    -addext "basicConstraints=critical,CA:false" \
    -keyout "$tmp/key.pem" -out "$tmp/certificate.pem" 2>/dev/null
  openssl pkcs12 -export -inkey "$tmp/key.pem" -in "$tmp/certificate.pem" \
    -out "$tmp/identity.p12" -passout "pass:$password"
  security create-keychain -p "$password" "$keychain"
  security import "$tmp/identity.p12" -k "$keychain" -P "$password" -T /usr/bin/codesign >/dev/null
  security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$password" "$keychain" >/dev/null
  rm -rf "$tmp"
  tmp=""
  echo "created the signing identity \"$identity\" in $keychain"
fi
security unlock-keychain -p "$(cat "$signing/password")" "$keychain"

cd "$root"
/usr/bin/swift build -c release --product bombadil-macos
built="$root/.build/release/bombadil-macos"
codesign --force --keychain "$keychain" --sign "$identity" --identifier dev.bombadil.macapp-driver "$built"

# Replace atomically via a unique temp file: macOS kills processes whose
# executable changed in place under its cached code signature.
dest_dir=$(dirname "$dest")
mkdir -p "$dest_dir"
dest_tmp=$(mktemp "$dest_dir/.bombadil-macos.XXXXXX")
cp "$built" "$dest_tmp"
chmod 755 "$dest_tmp"
mv -f "$dest_tmp" "$dest"
dest_tmp=""
echo "installed $dest"
codesign --display -r- "$dest" 2>&1 | grep designated
