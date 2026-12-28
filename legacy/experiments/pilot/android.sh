#!/bin/bash
set -eu
cd "$(dirname "$0")"
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
export PATH="$JAVA_HOME/bin:$PATH"
cp=$(tail -n1 ../build/gradle-home/.tmp/gradle-worker-classpath9977542471699382131txt)
if [ "$1" = build ]; then
lib=$(echo "$HOME"/.gradle/wrapper/dists/gradle-9.7.1-bin/*/gradle-9.7.1/lib)
jar=$(echo "$cp" | tr ':' '\n' |grep 'runtime_app_classes_jar'|head -1)
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$cp" -Xfriend-paths="$jar" -jvm-target 17 -d classes Mobile.kt
else
exec java -Djavax.net.ssl.trustStore="$PWD/ca.jks" -Djavax.net.ssl.trustStorePassword=changeit -cp "classes:$cp" com.hebo.codex.data.remote.MobileKt "$@"
fi
