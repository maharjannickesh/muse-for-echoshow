#!/bin/bash
set -e
cd "$(dirname "$0")"
PROJ=$(pwd)

# The Android SDK: ANDROID_HOME if set, else Android Studio's default place on a Mac. The newest build-tools and platform in it are used.
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
[ -d "$SDK/build-tools" ] || { echo "Android SDK not found at $SDK: install it or set ANDROID_HOME" >&2; exit 1; }
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
ANDROID_JAR=$(ls "$SDK"/platforms/android-*/android.jar | sort -V | tail -1)
# A JDK that can still compile Java 8 sources: JAVA_HOME_21 if set, else a JDK 21 found on this machine, else JAVA_HOME.
if [ -n "${JAVA_HOME_21:-}" ]; then JHOME="$JAVA_HOME_21"
elif ls -d "$HOME"/Library/Java/JavaVirtualMachines/jdk-21*/Contents/Home >/dev/null 2>&1; then JHOME=$(ls -d "$HOME"/Library/Java/JavaVirtualMachines/jdk-21*/Contents/Home | tail -1)
elif /usr/libexec/java_home -v 21 >/dev/null 2>&1; then JHOME=$(/usr/libexec/java_home -v 21)
elif [ -n "${JAVA_HOME:-}" ]; then JHOME="$JAVA_HOME"
else echo "No JDK found: install JDK 21 or set JAVA_HOME_21" >&2; exit 1; fi
JAVAC="$JHOME/bin/javac"
KEYTOOL="$JHOME/bin/keytool"



rm -rf build
mkdir -p build/gen build/classes build/out

echo "[1/6] aapt2 compile resources"
"$BT/aapt2" compile --dir res -o build/res.zip

echo "[2/6] aapt2 link"
# Target 28 on purpose: from 29 on, Android refuses an ordinary app's request to re-join
# Wi-Fi, which WifiHeal needs to clear the Echo's slow-radio state.
"$BT/aapt2" link -o build/base.apk \
    -I "$ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    --java build/gen \
    --min-sdk-version 28 --target-sdk-version 28 \
    --version-code 1 --version-name 1.0 \
    -A assets \
    build/res.zip

echo "[3/6] javac"
"$JAVAC" -source 8 -target 8 -nowarn \
    -classpath "$ANDROID_JAR:libs/sherpa-onnx-jvm-2.0.4.jar" \
    -d build/classes \
    $(find ${SRC_DIRS:-src} build/gen -name '*.java')

echo "[4/6] d8 -> classes.dex"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 30 --output build/ \
    $(find build/classes -name '*.class') libs/sherpa-onnx-jvm-2.0.4.jar

echo "[5/6] package dex into apk"
cp build/base.apk build/app-unsigned.apk
( cd build && zip -j -q app-unsigned.apk classes.dex )
( cd native && zip -r -q ../build/app-unsigned.apk lib )
"$BT/zipalign" -f -p 4 build/app-unsigned.apk build/app-aligned.apk

echo "[6/6] sign"
KS="$PROJ/debug.keystore"
if [ ! -f "$KS" ]; then
    "$KEYTOOL" -genkeypair -keystore "$KS" -alias d \
        -keypass android -storepass android \
        -dname "CN=Muse Native" -keyalg RSA -keysize 2048 -validity 10000
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --out build/muse-native.apk build/app-aligned.apk

echo "DONE -> $PROJ/build/muse-native.apk"
"$BT/apksigner" verify --print-certs build/muse-native.apk | grep -i 'Signer #1 certificate DN' | head -1
"$BT/aapt2" dump badging build/muse-native.apk 2>/dev/null | grep -E '^package:|application-label:|sdkVersion:'
