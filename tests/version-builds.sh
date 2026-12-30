#!/bin/bash
# Offline rehearsal only. Never change the working checkout or use distribution keys.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/environment.sh
work=$(mktemp -d "${TMPDIR:-/tmp}/tma-version.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
unset ANDROID_KEYSTORE_FILE ANDROID_KEY_ALIAS ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_PASSWORD
git ls-files -z --cached --others --exclude-standard -- android scripts tests/integration server/config.json server-rs/Cargo.toml server-rs/Cargo.lock |
    tar -cf - --null -T - | tar -xf - -C "$work"
cd "$work"
for TAG in v0.2.0-rc.6 v0.2.0; do
    export TAG
    python3 scripts/release.py prepare "$TAG"
    bash scripts/android.sh --offline :app:assembleRelease
    bash scripts/package-android.sh rehearsal
    "$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging android/app/build/outputs/apk/release/app-release-unsigned.apk |
        python3 scripts/release.py check-apk "$TAG"
done
