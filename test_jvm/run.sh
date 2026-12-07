#!/bin/sh
# Compiles the platform-independent codec and its tests into $1 (default /tmp/ytd.jar).
set -e
cd "$(dirname "$0")/.."
OUT=${1:-/tmp/ytd.jar}
kotlinc native/kotlin/core/*.kt test_jvm/CodecTest.kt -include-runtime -d "$OUT"
java -jar "$OUT" unit
