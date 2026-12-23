#!/bin/bash
# Installs the built app on the Echo over adb, gives it the permissions it needs and hands it your SDK token.
# Usage: ./install.sh [adb serial, e.g. 192.168.1.50:5555]      (build first with ./build.sh)
set -e
cd "$(dirname "$0")"
ADB="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"; [ -x "$ADB" ] || ADB=adb
a() { if [ -n "$SERIAL" ]; then "$ADB" -s "$SERIAL" "$@"; else "$ADB" "$@"; fi; }
SERIAL="$1"; PKG=com.musenative.app
[ -f build/muse-native.apk ] || { echo "Run ./build.sh first" >&2; exit 1; }
a install -r build/muse-native.apk
a shell pm grant $PKG android.permission.RECORD_AUDIO
a shell pm grant $PKG android.permission.ACCESS_FINE_LOCATION
a shell appops set $PKG WRITE_SETTINGS allow          # lets the app dim the screen in a dark room
a shell am start -n $PKG/.MainActivity >/dev/null
sleep 3
if [ -f secrets/sdk_token ]; then
    a push secrets/sdk_token /sdcard/Android/data/$PKG/files/sdk_token >/dev/null   # the app moves it into its private storage
    a shell am start -n $PKG/.MainActivity >/dev/null
    echo "SDK token handed to the app."
else
    echo "No secrets/sdk_token file: the app will say 'No valid SDK token on this device' until you add one (see README)."
fi
echo "Installed. Press the Home button on the Echo and choose Muse as the home app if asked."
