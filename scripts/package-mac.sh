#!/bin/bash
# Staging only. Notarization and publication are separate, explicit operations.
set -euo pipefail
cd "$(dirname "$0")/.."
mode=${1:-internal}
case "$mode" in
    internal) ;;
    signed) : "${MAC_APP_IDENTITY:?Developer ID Application identity required}" "${MAC_INSTALLER_IDENTITY:?Developer ID Installer identity required}" ;;
    *) exit 2 ;;
esac
binary=artifacts/mac-build/release/tapmyagent
version=$("$binary" --version | awk '{print $2}')
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[a-z]+\.[0-9]+)?$ ]]
expected=$(awk -F'"' '/^version = / { print $2; exit }' server-rs/Cargo.toml)
[[ "$version" == "$expected" ]] || { echo "Rebuild the Mac binary for $expected" >&2; exit 1; }
arch=$(uname -m)
out="$PWD/artifacts/distribution/$mode"
mkdir -p "$out"
work=$(mktemp -d "$out/.pkg.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
name="TapMyAgent-Mac-$version-$arch-$mode.pkg"
mkdir "$work/payload"
tool="$work/payload/tapmyagent"
install -m 755 "$binary" "$tool"
pkgargs=()
if [[ $mode == signed ]]; then
    [[ "$MAC_APP_IDENTITY" == "Developer ID Application: "* && "$MAC_INSTALLER_IDENTITY" == "Developer ID Installer: "* ]]
    codesign --force --timestamp --options runtime --sign "$MAC_APP_IDENTITY" "$tool"
    pkgargs=(--sign "$MAC_INSTALLER_IDENTITY" --timestamp)
fi
# Apple Silicon binaries have a linker-generated ad hoc signature. Intel may have none.
if [[ $mode == signed || $arch == arm64 ]] || codesign -d "$tool" 2>/dev/null; then
    codesign --verify --strict "$tool"
fi
lipo -verify_arch "$arch" "$tool"
pkgbuild --root "$work/payload" --install-location /usr/local/libexec/tapmyagent \
    --identifier com.tapmyagent.gateway --version "$version" --ownership recommended \
    ${pkgargs[@]+"${pkgargs[@]}"} "$work/$name"
if [[ $mode == signed ]]; then pkgutil --check-signature "$work/$name"; fi
pkgutil --expand-full "$work/$name" "$work/expanded"
cmp "$tool" "$work/expanded/Payload/tapmyagent"
python3 tests/distribution.py "$work/expanded/Payload/tapmyagent"
mv "$work/$name" "$out/$name"
(cd "$out" && shasum -a 256 "$name" > "$name.sha256" && shasum -a 256 -c "$name.sha256")
