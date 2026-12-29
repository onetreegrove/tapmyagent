#!/bin/bash
# Always start with an unsigned release build. Internal packages remain unsigned.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/environment.sh
mode=${1:-internal}
case "$mode" in
    internal|rehearsal) ;;
    signed)
        : "${ANDROID_KEYSTORE_FILE:?}" "${ANDROID_KEY_ALIAS:?}" "${ANDROID_KEYSTORE_PASSWORD:?}" "${ANDROID_KEY_PASSWORD:?}" "${ANDROID_SIGNER_SHA256:?}"
        [[ "$ANDROID_SIGNER_SHA256" =~ ^[a-fA-F0-9]{64}$ ]] ;;
    *) exit 2 ;;
esac
tools="${ANDROID_HOME:?}/build-tools/${ANDROID_BUILD_TOOLS:-36.0.0}"
apk=android/app/build/outputs/apk/release/app-release-unsigned.apk
python3 scripts/check-release-apk.py
"$tools/zipalign" -c -P 16 4 "$apk"
badging=$("$tools/aapt" dump badging "$apk")
grep -q "^package: name='com.tapmyagent.android' " <<<"$badging"
if grep -Eq "application-debuggable" <<<"$badging"; then exit 1; fi
grep -q REQUEST_INSTALL_PACKAGES <<<"$badging"
manifest=$("$tools/aapt" dump xmltree "$apk" AndroidManifest.xml)
for field in allowBackup usesCleartextTraffic; do
    grep -Eq "android:$field.*\(type 0x12\)0x0$" <<<"$manifest"
done
network=$("$tools/aapt2" dump resources "$apk" | awk '/ xml\/network_security_config$/{getline; print $3}')
[[ "$network" == res/*.xml ]]
policy=$("$tools/aapt" dump xmltree "$apk" "$network")
grep -Fq "cleartextTrafficPermitted=(type 0x12)0x0" <<<"$policy"
if grep -E 'cleartextTrafficPermitted=|E: (domain-config|debug-overrides)' <<<"$policy" | grep -vFq 'cleartextTrafficPermitted=(type 0x12)0x0'; then exit 1; fi
version=$(sed -n "1s/.*versionName='\([^']*\)'.*/\1/p" <<<"$badging")
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-rc\.[1-9][0-9]*)?$ ]]
config=android/app/build.gradle.kts
base=$(awk -F'"' '/^ +versionName = / { print $2 }' "$config")
suffix=$(awk -F'"' '/^ +release \{/ { release=1 } release && /versionNameSuffix = / { print $2; exit }' "$config")
code=$(awk '/^ +versionCode = / { print $3 }' "$config")
if [[ "$version" != "$base$suffix" || "$badging" != *"versionCode='$code'"* ]]; then
    echo "Rebuild the release APK for $base$suffix ($code)" >&2
    exit 1
fi
out="$PWD/artifacts/distribution/$mode"
mkdir -p "$out"
work=$(mktemp -d "$out/.apk.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
name="TapMyAgent-Android-$version-$mode.apk"
if [[ $mode == rehearsal ]]; then
    umask 077
    export ANDROID_KEYSTORE_FILE="$work/temporary.p12" ANDROID_KEY_ALIAS=qa
    ANDROID_KEYSTORE_PASSWORD=$(openssl rand -hex 24)
    export ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_PASSWORD="$ANDROID_KEYSTORE_PASSWORD"
    keytool -genkeypair -alias qa -keyalg RSA -keysize 2048 -validity 1 -dname CN=TapMyAgent-Test \
        -keystore "$ANDROID_KEYSTORE_FILE" -storepass:env ANDROID_KEYSTORE_PASSWORD
    ANDROID_SIGNER_SHA256=$(keytool -exportcert -alias qa -keystore "$ANDROID_KEYSTORE_FILE" \
        -storepass:env ANDROID_KEYSTORE_PASSWORD | shasum -a 256 | awk '{print $1}')
fi
if [[ $mode != internal ]]; then
    "$tools/apksigner" sign --ks "$ANDROID_KEYSTORE_FILE" --ks-key-alias "$ANDROID_KEY_ALIAS" \
        --ks-pass env:ANDROID_KEYSTORE_PASSWORD --key-pass env:ANDROID_KEY_PASSWORD \
        --out "$work/$name" "$apk"
    signer=$("$tools/apksigner" verify --print-certs "$work/$name" | awk '/certificate SHA-256 digest:/{print $NF}')
    [[ "$signer" == "$(tr 'A-F' 'a-f' <<<"$ANDROID_SIGNER_SHA256")" ]]
    "$tools/zipalign" -c -P 16 4 "$work/$name"
    if [[ $mode == rehearsal ]]; then
        echo "Ephemeral signing and signer verification OK"
        exit 0
    fi
else
    cp "$apk" "$work/$name"
fi
mv "$work/$name" "$out/$name"
(cd "$out" && shasum -a 256 "$name" > "$name.sha256" && shasum -a 256 -c "$name.sha256")
