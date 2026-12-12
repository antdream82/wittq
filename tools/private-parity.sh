#!/usr/bin/env bash
# Run after :app:testDebugUnitTest :app:assembleDebug. No Android device or network required.
set -eu
cd "$(dirname "$0")/.."
classes="$PWD/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"
test -f "$classes/com/fortq/wittq/Dd4d76Engine.class"
lib=( "${GRADLE_USER_HOME:-$HOME/.gradle}"/wrapper/dists/gradle-9.1.0-bin/*/gradle-9.1.0/lib )
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
java -XX:ActiveProcessorCount=2 -Xmx1g -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -classpath "$classes:$lib/kotlin-stdlib-2.2.0.jar" \
    -Xfriend-paths="$classes" -d "$tmp/check.jar" tools/PrivateParity.kt
java -XX:ActiveProcessorCount=2 -Xmx768m -cp "$tmp/check.jar:$classes:$lib/*" \
    com.fortq.wittq.PrivateParityKt "${1:?private handoff directory}" "${2:?licensed seed path}"
