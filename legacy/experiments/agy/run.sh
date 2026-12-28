#!/bin/bash
set -eu
cd "$(dirname "$0")"
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
export PATH="$JAVA_HOME/bin:$PATH"
file=$(ls -t ../build/gradle-home/.tmp/gradle-worker-classpath* | head -1)
cp=$(tail -n1 "$file")
jar=$(echo "$cp" | tr ':' '\n' | grep 'runtime_app_classes_jar' | head -1)
test -f "$jar"
java -cp "../build/gradle-9.6.1/lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$cp" -Xfriend-paths="$jar" -jvm-target 17 -d classes Driver.kt
exec java -Djavax.net.ssl.trustStore="$PWD/../pilot/ca.jks" -Djavax.net.ssl.trustStorePassword=changeit -cp "classes:$cp" com.hebo.codex.ui.agy.DriverKt "$@"
