#!/bin/sh
# Compiles the pure-Java pairing and store layers (Java 8 source level, no libraries) and runs their
# tests on the desktop JVM, then proves the Android layer compiles against android.jar.
# Touches no network and no device.
set -eu

ROOT="$(cd "$(dirname "$0")" && pwd)"
# A JDK that can still compile Java 8 sources: JAVA_HOME_21 if set, else a JDK 21 found on this machine, else JAVA_HOME.
if [ -n "${JAVA_HOME_21:-}" ]; then JAVA_HOME="$JAVA_HOME_21"
elif ls -d "$HOME"/Library/Java/JavaVirtualMachines/jdk-21*/Contents/Home >/dev/null 2>&1; then JAVA_HOME=$(ls -d "$HOME"/Library/Java/JavaVirtualMachines/jdk-21*/Contents/Home | tail -1)
elif /usr/libexec/java_home -v 21 >/dev/null 2>&1; then JAVA_HOME=$(/usr/libexec/java_home -v 21)
elif [ -n "${JAVA_HOME:-}" ]; then JAVA_HOME="$JAVA_HOME"
else echo "No JDK found: install JDK 21 or set JAVA_HOME_21" >&2; exit 1; fi
JAVAC="$JAVA_HOME/bin/javac"
JAVA="$JAVA_HOME/bin/java"
# The Muse Gadget SDK checkout the vectors come from (read only).
SDK="${MUSE_GADGET_SDK:-$ROOT/../muse-gadget-sdk}"
PAIRING_VECTORS="$SDK/esp32/tests/vectors/link_pairing_v5.json"
TOKEN_PROOF_VECTORS="$SDK/protocols/test-vectors/mg-token-proof-v1.json"
for f in "$PAIRING_VECTORS" "$TOKEN_PROOF_VECTORS"; do
    [ -f "$f" ] || { echo "missing vector file: $f (set MUSE_GADGET_SDK)" >&2; exit 2; }
done

OUT="$(mktemp -d "${TMPDIR:-/tmp}/muse-pairing-test.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/classes" "$OUT/android" "$OUT/tmp"

# Pure Java: pairing, store, and the two things they lean on (the other agent's HKDF, and the
# Credentials interface the store implements).
CREDENTIALS="$ROOT/src/com/musenative/voice/Credentials.java"
if [ ! -f "$CREDENTIALS" ]; then
    # The voice side has not written its interface yet: compile against CREDENTIALS_CONTRACT.md's text.
    echo "NOTE: $CREDENTIALS is missing; using a stand-in copied from CREDENTIALS_CONTRACT.md"
    mkdir -p "$OUT/stub/com/musenative/voice"
    CREDENTIALS="$OUT/stub/com/musenative/voice/Credentials.java"
    cat > "$CREDENTIALS" <<'STUB'
package com.musenative.voice;

public interface Credentials {
    String getAccessToken();
    String getApiUrlV2();
    String getNoiseHost();
    String getNodeId();
    String getPreferredVmId();
    boolean isCurrent();
}
STUB
fi
PURE="$(find "$ROOT/src/com/musenative/pairing" -maxdepth 1 -name '*.java')
$(find "$ROOT/src/com/musenative/store" -name '*.java')
$ROOT/src/com/musenative/crypto/Hkdf.java
$CREDENTIALS"
TESTS="$(find "$ROOT/test/com/musenative/pairing" -name '*.java')"

echo "== javac --release 8 (pure Java + tests)"
# shellcheck disable=SC2086
"$JAVAC" --release 8 -Xlint:all -Xlint:-options -Werror -d "$OUT/classes" $PURE $TESTS

if grep -rlE '^import (android|org\.json)' "$ROOT/src/com/musenative/pairing"/*.java "$ROOT/src/com/musenative/store"; then
    echo "pure-Java layer imports Android classes" >&2
    exit 1
fi

echo "== tests"
"$JAVA" -cp "$OUT/classes" \
    -Dvectors.pairing="$PAIRING_VECTORS" \
    -Dvectors.tokenproof="$TOKEN_PROOF_VECTORS" \
    -Dtest.tmp="$OUT/tmp" \
    com.musenative.pairing.PairingTests

ANDROID_JAR="$(ls -d "$HOME"/Library/Android/sdk/platforms/android-*/android.jar 2>/dev/null | sort -t- -k2 -n | tail -1 || true)"
if [ -n "$ANDROID_JAR" ]; then
    echo "== javac --release 8 (Android layer, against $ANDROID_JAR)"
    # shellcheck disable=SC2046
    "$JAVAC" --release 8 -Xlint:all -Xlint:-options -Xlint:-deprecation -Werror \
        -classpath "$ANDROID_JAR:$OUT/classes" -d "$OUT/android" \
        $(find "$ROOT/src/com/musenative/pairing/android" -name '*.java')
    echo "Android layer compiles"
else
    echo "== no android.jar found; Android layer NOT compiled" >&2
    exit 3
fi
