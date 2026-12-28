#!/bin/bash
set -eu
w="$PWD"
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
export PATH="$JAVA_HOME/bin:$PATH"
lib=$(echo "$HOME"/.gradle/wrapper/dists/gradle-9.7.1-bin/*/gradle-9.7.1/lib)
cp=$(printf '%s:' "$w"/*.jar "$lib"/kotlin-stdlib-*.jar "$lib"/kotlinx-serialization-*.jar "$lib"/annotations-*.jar)
src=$w/../../../android/app/src/main/java/com/hebo/codex
( sed '/^import androidx.lifecycle/d; /^    companion object {/,/^    }$/d; s/) : ViewModel() {/) { private val viewModelScope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)/' "$src/ui/screens/home/NewTaskViewModel.kt" ) > Vm.kt
(echo 'package com.hebo.codex.ui.screens.chat'; sed -n '69,99p' "$src/ui/screens/chat/ChatComposerSupport.kt") > Shell.kt
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "${cp}$w/classes" -Xfriend-paths="$w/classes" -jvm-target 17 -d "$w/probes" ProbeFull.kt FakeRepo.kt Vm.kt Shell.kt "$src/domain/ConversationEvents.kt" "$src/domain/ConversationItems.kt" "$src/data/remote/ProtocolMapper.kt"
java -cp "probes:classes:$cp" review.ProbeFullKt |tee observed-full
