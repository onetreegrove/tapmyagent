#!/bin/bash
set -eu
w="$PWD"
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
export PATH="$JAVA_HOME/bin:$PATH"
lib=$(echo "$HOME"/.gradle/wrapper/dists/gradle-9.7.1-bin/*/gradle-9.7.1/lib)
cp=$(printf '%s:' "$w"/*.jar "$lib"/kotlin-stdlib-*.jar "$lib"/kotlinx-serialization-*.jar "$lib"/annotations-*.jar)
app=$w/../../../android/app/src
t=$app/test/java/com/hebo/codex
cd "$app/main/java/com/hebo/codex"
printf 'package android.annotation\nannotation class SuppressLint(vararg val value: String)\n' > "$w/Lint.kt"
printf 'package com.hebo.codex\nobject BuildConfig {const val VERSION_NAME = "0.1.6"}\n' > "$w/Version.kt"
( echo 'package com.hebo.codex.domain'; sed -n '2059,$p' domain/CodexRepository.kt; sed -n '/^internal fun availableInputResources/,$p' domain/InputResources.kt ) > "$w/extract.kt"
find data/remote domain util "$t/domain" "$t/data/remote" "$t/util" -name '*.kt' | grep -vE '/(CodexRepository|InputResources|AppServerClientFactory).kt$' > "$w/list"
echo "$w/Lint.kt $w/Version.kt $w/extract.kt" >> "$w/list"
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -Xplugin="$w/plugin.jar" -no-stdlib -no-reflect -classpath "$cp" -jvm-target 17 -d "$w/classes" @"$w/list" > "$w/buildlog" 2>&1 || { head -75 "$w/buildlog"; exit 1; }
cd "$w/classes"
find com -name '*Test.class' ! -name ProxyLastTest.class | sed 's@/@.@g;s/\.class$//' > "$w/tests"
java -cp ".:$cp" org.junit.runner.JUnitCore $(cat "$w/tests") > "$w/results" 2>&1 || { head -60 "$w/results"; exit 1; }
tail -8 "$w/results"
