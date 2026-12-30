#!/bin/bash
set -euo pipefail
src=$(cd "$(dirname "$0")" && pwd -P)
source "$src/../../scripts/environment.sh"
# Keep stdin exclusively for the JVM pairing handshake.
"$ROOT/scripts/android.sh" --offline --quiet :app:exportIntegrationClasspath </dev/null >&2
out="$ROOT/android/app/build/integration"
cp=$(cat "$out/classpath")
gradle=$(cat "$out/gradle-home")
jar=$(printf '%s' "$cp" | tr ':' '\n' | awk '/runtime_app_classes_jar/ { matchpath=$0 } END { print matchpath }')
if [[ ! -f "$jar" ]]; then echo "找不到当前构建的 Android 测试类" >&2; exit 1; fi
temp=$(mktemp -d "${TMPDIR:-/tmp}/tapmyagent-jvm.XXXXXXXX")
trap 'rm -rf "$temp"' EXIT
cert="$ROOT/android/app/src/preview/res/raw/codex_share.pem"
if [[ -n "${TMA_TEST_TLS:-}" ]]; then cert="$TMA_TEST_TLS/tls.pem"; fi
keytool -importcert -noprompt -alias mac -file "$cert" \
  -keystore "$temp/trust.p12" -storetype PKCS12 -storepass changeit </dev/null >&2
java -cp "$gradle/lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect \
  -classpath "$cp" -Xfriend-paths="$jar" -jvm-target 17 -d "$temp/classes" "$src/Driver.kt" </dev/null >&2
java -Djavax.net.ssl.trustStore="$temp/trust.p12" -Djavax.net.ssl.trustStorePassword=changeit \
  -cp "$temp/classes:$cp" com.tapmyagent.android.integration.DriverKt "$@"
