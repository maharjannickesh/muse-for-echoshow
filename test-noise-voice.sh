#!/bin/sh
# Compiles com.musenative.{crypto,noise,voice} plus their tests with JDK 21's
# javac at --release 8 (no Android, no libraries) and runs every test main.
# Needs nothing but the JDK; the vectors in test/vectors are checked in.
# To regenerate them from the Python SDK: python3 -I test/gen_vectors.py <sdk repo>
set -eu
cd "$(dirname "$0")"
# A JDK that can still compile Java 8 sources: JAVA_HOME_21 if set, else a JDK 21 found on this machine, else JAVA_HOME.
if [ -n "${JAVA_HOME_21:-}" ]; then JAVA_HOME="$JAVA_HOME_21"
elif ls -d "$HOME"/Library/Java/JavaVirtualMachines/jdk-21*/Contents/Home >/dev/null 2>&1; then JAVA_HOME=$(ls -d "$HOME"/Library/Java/JavaVirtualMachines/jdk-21*/Contents/Home | tail -1)
elif /usr/libexec/java_home -v 21 >/dev/null 2>&1; then JAVA_HOME=$(/usr/libexec/java_home -v 21)
elif [ -n "${JAVA_HOME:-}" ]; then JAVA_HOME="$JAVA_HOME"
else echo "No JDK found: install JDK 21 or set JAVA_HOME_21" >&2; exit 1; fi
OUT="${TMPDIR:-/tmp}/muse-native-noise-voice-classes.$$"
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT"
"$JAVA_HOME/bin/javac" --release 8 -Xlint:all -Xlint:-options -Xlint:-serial -Werror -d "$OUT" \
    src/com/musenative/crypto/*.java src/com/musenative/noise/*.java src/com/musenative/voice/*.java \
    test/com/musenative/crypto/*.java test/com/musenative/noise/*.java test/com/musenative/voice/*.java
# No Android or third-party imports in these packages.
if grep -nE '^import (android|androidx|org\.json|okhttp3|com\.google)\.' \
    src/com/musenative/crypto/*.java src/com/musenative/noise/*.java src/com/musenative/voice/*.java; then
    echo "FAIL: non-JDK import" >&2
    exit 1
fi
for test in com.musenative.crypto.CryptoTest com.musenative.noise.NoiseVectorTest \
    com.musenative.noise.TransportTest com.musenative.voice.ApiTest \
    com.musenative.voice.VoiceVectorTest com.musenative.voice.VoiceLoopbackTest; do
    "$JAVA_HOME/bin/java" -Xss512k -cp "$OUT" "$test"
done
echo "ALL NOISE/VOICE TESTS PASSED"
