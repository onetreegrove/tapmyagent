#!/bin/bash
# Explicit submission only, never called by CI or internal packaging.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${NOTARY_PROFILE:?Set the notarytool keychain profile name}"
[[ $# == 2 && $1 == --submit && $2 == TapMyAgent-Mac-*-signed.pkg && $2 != */* ]]
cd artifacts/distribution/signed
shasum -a 256 -c "$2.sha256"
pkgutil --check-signature "$2" | grep 'Developer ID Installer:' >/dev/null
xcrun notarytool submit "$2" --keychain-profile "$NOTARY_PROFILE" --wait
xcrun stapler staple "$2"
xcrun stapler validate "$2"
spctl --assess --type install --verbose "$2"
shasum -a 256 "$2" > "$2.sha256"
