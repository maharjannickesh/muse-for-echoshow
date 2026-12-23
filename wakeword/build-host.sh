#!/usr/bin/env bash
# Host proof build (macOS, Apple clang): the same engine sources and flags
# as build-android.sh, linked into build/host/ww-run.
set -euo pipefail
HERE=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
CC=${CC:-cc}
CXX=${CXX:-c++}
OUT="$HERE/build/host"
OBJ="$OUT/obj.$$"
PTE_TEMPLATE="$HERE/jni/hey_muse_pte_macho.S.in"
# shellcheck source=common.sh
source "$HERE/common.sh"
TARGET_FLAGS=(-arch "$(uname -m)")
mkdir -p "$OBJ"
trap 'rm -rf -- "${OBJ:?}"' EXIT
fetch_deps
compile_engine
finish_compiles
"$CC" "${TARGET_FLAGS[@]}" -O2 -std=c11 -Wall -Wextra -I"$WW/include" -I"$HERE/jni" \
    -c "$HERE/tools/ww_run_host.c" -o "$OBJ/ww_run_host.o"
"$CXX" "${TARGET_FLAGS[@]}" -o "$OUT/ww-run.part" "$OBJ"/*.o -Wl,-dead_strip -lm
mv -- "$OUT/ww-run.part" "$OUT/ww-run"
printf 'Built %s\n' "$OUT/ww-run"
