#!/usr/bin/env bash
# Builds Meta's Hey Muse runner + the HeyMuse JNI as an Android
# armeabi-v7a shared library (API 30), following linux/wakeword/build.sh.
#   build-android.sh            -> build/android/libmuse_wakeword.so
#                                  and ../native/lib/armeabi-v7a/libmuse_wakeword.so
# Env: ANDROID_NDK (default ~/Library/Android/sdk/ndk/27.2.12479018), MUSE_SDK.
set -euo pipefail
HERE=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
NDK=${ANDROID_NDK:-$HOME/Library/Android/sdk/ndk/27.2.12479018}
BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
API=30
CC="$BIN/armv7a-linux-androideabi$API-clang"
CXX="$BIN/armv7a-linux-androideabi$API-clang++"
[[ -x $CC && -x $CXX ]] || { echo "NDK clang not found at $BIN" >&2; exit 1; }
TARGET_FLAGS=(-march=armv7-a -mthumb -mfpu=neon -mfloat-abi=softfp)
OUT="$HERE/build/android"
OBJ="$OUT/obj.$$"
INSTALL="$HERE/../native/lib/armeabi-v7a"
# shellcheck source=common.sh
source "$HERE/common.sh"
PTE_TEMPLATE="$WW/hey_muse_pte.S.in"
mkdir -p "$OBJ" "$INSTALL"
trap 'rm -rf -- "${OBJ:?}"' EXIT
fetch_deps
compile_engine
add cc "$HERE/jni/hey_muse_jni.c" -I"$WW/include" -I"$HERE/jni"
finish_compiles

cat > "$OBJ/exports.map" <<'MAP'
{ global: Java_com_musenative_wake_HeyMuse_*;
          ww_runner_create; ww_runner_destroy; ww_runner_reset; ww_runner_feed;
          ww_runner_set_listening; ww_runner_set_suppressed; ww_runner_ok;
          ww_runner_set_score_hook; muse_ww_resampler_create; muse_ww_resampler_destroy;
          muse_ww_resampler_reset; muse_ww_resampler_feed; local: *; };
MAP
"$CXX" "${TARGET_FLAGS[@]}" -shared -static-libstdc++ -o "$OUT/libmuse_wakeword.so.part" "$OBJ"/*.o \
    -Wl,--gc-sections -Wl,-O1 -Wl,--version-script="$OBJ/exports.map" -Wl,-z,defs \
    -Wl,-z,noexecstack -Wl,-z,relro,-z,now -Wl,-soname,libmuse_wakeword.so \
    -Wl,--exclude-libs,ALL -lm
"$BIN/llvm-strip" --strip-unneeded "$OUT/libmuse_wakeword.so.part"
mv -- "$OUT/libmuse_wakeword.so.part" "$OUT/libmuse_wakeword.so"
cp -- "$OUT/libmuse_wakeword.so" "$INSTALL/libmuse_wakeword.so.part"
mv -- "$INSTALL/libmuse_wakeword.so.part" "$INSTALL/libmuse_wakeword.so"
printf 'Built %s (%s bytes)\n' "$INSTALL/libmuse_wakeword.so" "$(stat -f %z "$INSTALL/libmuse_wakeword.so")"
