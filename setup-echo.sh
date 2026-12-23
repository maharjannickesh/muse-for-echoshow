#!/bin/bash
# Optional one-time (and after-reboot) tweaks for an Echo Show 5 (2nd gen) on LineageOS 18.1.
# These are the settings used on the author's device; none of them is needed for the app to run.
# Usage: ./setup-echo.sh [adb serial]
cd "$(dirname "$0")"
ADB="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"; [ -x "$ADB" ] || ADB=adb
a() { if [ -n "$SERIAL" ]; then "$ADB" -s "$SERIAL" "$@"; else "$ADB" "$@"; fi; }
SERIAL="$1"
a root >/dev/null 2>&1; sleep 3; [ -n "$SERIAL" ] && "$ADB" connect "$SERIAL" >/dev/null 2>&1
a shell svc power stayon true                       # the screen never sleeps (the app blanks it itself in the dark)
a shell iw dev wlan0 set power_save off             # Wi-Fi power saving makes calls start seconds late
a shell tinymix 84 116                              # speaker amplifier level (0-158); lost on every reboot
a shell cmd package install-existing com.android.bluetooth >/dev/null 2>&1   # needed for pairing if Bluetooth was removed
a shell svc bluetooth enable
echo "Done."
