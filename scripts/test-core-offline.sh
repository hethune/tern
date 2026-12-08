#!/bin/bash
# Optional verifier for machines with a cached Kotlin compiler and JUnit but no network.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
: "${KOTLIN_COMPILER_LIB:?Set KOTLIN_COMPILER_LIB to the directory containing Kotlin compiler JARs}"
: "${GSON_JAR:?Set GSON_JAR}"
: "${JUNIT_JAR:?Set JUNIT_JAR}"
: "${HAMCREST_JAR:?Set HAMCREST_JAR}"
OUT="$ROOT/core/build/offline"
mkdir -p "$OUT"
STDLIB=$(find "$KOTLIN_COMPILER_LIB" -maxdepth 1 -name 'kotlin-stdlib-[0-9]*.jar' -print -quit)
ANNOTATIONS=$(find "$KOTLIN_COMPILER_LIB" -maxdepth 1 -name 'annotations-*.jar' -print -quit)
CP="$STDLIB:$GSON_JAR:$JUNIT_JAR:$HAMCREST_JAR:$ANNOTATIONS"
SOURCES=()
while IFS= read -r f; do SOURCES+=("$f"); done < <(find "$ROOT/core/src" -name '*.kt')
java -cp "$KOTLIN_COMPILER_LIB/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -jvm-target 1.8 -classpath "$CP" -d "$OUT/tests.jar" "${SOURCES[@]}"
TESTS=()
while IFS= read -r f; do TESTS+=("dev.surgebridge.core.$(basename "$f" .kt)"); done < <(find "$ROOT/core/src/test" -name '*Test.kt')
java -cp "$OUT/tests.jar:$ROOT/core/src/main/resources:$CP" org.junit.runner.JUnitCore "${TESTS[@]}"
