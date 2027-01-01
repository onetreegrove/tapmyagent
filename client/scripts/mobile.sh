#!/usr/bin/env bash
# Build packaged ARM64 apps. Nothing is installed on connected devices.
set -euo pipefail
cd "$(dirname "$0")/.."
out="$PWD/../artifacts/mobile"
mkdir -p "$out"

# Only replace the entry we just built. Keep other recorded hashes intact.
update_preview_checksum() (
  cd "$out"
  local tmp
  tmp=$(mktemp .SHA256SUMS.XXXXXX)
  if [[ -f SHA256SUMS ]]; then
    awk -v name="$1" '$2 != name' SHA256SUMS > "$tmp"
  fi
  shasum -a 256 "$1" >> "$tmp"
  mv "$tmp" SHA256SUMS
)

case "${1:-}" in
  android|android-release|android-rehearse|android-candidate|android-deliver)
    if [[ -z "${JAVA_HOME:-}" && -d /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ]]; then
      export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
    fi
    if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
    export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
    export NDK_HOME="${NDK_HOME:-$ANDROID_HOME/ndk/29.0.14206865}"
    tools="$ANDROID_HOME/build-tools/37.0.0"
    if [[ "$1" == android-deliver ]]; then
      shift
      exec python3 scripts/android_delivery.py "$@"
    fi
    [[ -f "$NDK_HOME/source.properties" && -x "$tools/apksigner" ]] || {
      echo "请按 client/README.md 配置 NDK_HOME 和 Android Build Tools 37.0.0" >&2
      exit 1
    }
    if [[ "$1" != android ]]; then
      exec python3 scripts/android_release.py "$@"
    fi
    if [[ ! -f src-tauri/gen/android/gradlew ]]; then
      bun run tauri android init --ci --skip-targets-install
    fi
    # Keep the installable debug build small. Set CARGO_PROFILE_DEV_DEBUG=2
    # and CARGO_PROFILE_DEV_STRIP=none when debugging native stack traces.
    export CARGO_PROFILE_DEV_DEBUG="${CARGO_PROFILE_DEV_DEBUG:-0}"
    export CARGO_PROFILE_DEV_STRIP="${CARGO_PROFILE_DEV_STRIP:-symbols}"
    bun run tauri android build --ci --debug --target aarch64 --apk
    apk=src-tauri/gen/android/app/build/outputs/apk/universal/debug/app-universal-debug.apk
    "$tools/apksigner" verify --verbose "$apk"
    "$tools/zipalign" -c -P 16 4 "$apk"
    manifest=$("$tools/aapt" dump badging "$apk")
    grep -F "package: name='com.tapmyagent.client.preview'" <<<"$manifest"
    grep -F "native-code: 'arm64-v8a'" <<<"$manifest"
    grep -F 'android.permission.ACCESS_LOCAL_NETWORK' <<<"$manifest"
    grep -F "launchable-activity: name='com.tapmyagent.client.preview.MainActivity'" <<<"$manifest"
    unzip -p "$apk" lib/arm64-v8a/libtap_client.so | cmp - src-tauri/target/aarch64-linux-android/debug/libtap_client.so
    install -m 644 "$apk" "$out/TapMyAgent-arm64-debug.apk"
    update_preview_checksum TapMyAgent-arm64-debug.apk
    ;;
  ios|ios-unsigned)
    if [[ "$1" == ios ]]; then
      : "${APPLE_DEVELOPMENT_TEAM:?请设置 Xcode 开发团队 ID，或运行 bun run ios:unsigned 仅验证归档}"
      options=(--export-method debugging)
    else
      options=(--no-sign --archive-only)
    fi
    if [[ ! -f src-tauri/gen/apple/tapmyagent-client.xcodeproj/project.pbxproj ]]; then
      bun run tauri ios init --ci --skip-targets-install
    fi
    bun run tauri ios build --ci --target aarch64 "${options[@]}"
    archive=src-tauri/gen/apple/build/tapmyagent-client_iOS.xcarchive
    app="$archive/Products/Applications/TapMyAgent Preview.app"
    info="$app/Info.plist"
    plutil -extract DTPlatformName raw "$info" | grep -x iphoneos
    plutil -extract CFBundleIdentifier raw "$info" | grep -Fx com.tapmyagent.client.preview
    plutil -extract NSLocalNetworkUsageDescription raw "$info"
    xcrun lipo "$app/$(plutil -extract CFBundleExecutable raw "$info")" -verify_arch arm64
    if [[ "$1" == ios-unsigned ]]; then
      ditto -c -k --keepParent "$archive" "$out/TapMyAgent-iphoneos-arm64-unsigned.xcarchive.zip"
      update_preview_checksum TapMyAgent-iphoneos-arm64-unsigned.xcarchive.zip
    fi
    ;;
  *)
    echo "Usage: bash scripts/mobile.sh android|android-release|android-rehearse|android-deliver|ios|ios-unsigned" >&2
    exit 2
    ;;
esac
