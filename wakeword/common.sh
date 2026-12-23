# Sourced by build-android.sh and build-host.sh. Mirrors Meta's
# linux/wakeword/build.sh (source lists, flags, model embed) with macOS
# bash 3.2 / BSD tool substitutes (shasum, stat -f, no mapfile, no nproc).
# Expects: HERE, CC, CXX, OBJ, TARGET_FLAGS (array), PTE_TEMPLATE set by caller.

SDK=${MUSE_SDK:-$HERE/../../muse-gadget-sdk}
WW="$SDK/esp32/components/muse_wakeword"
LNX="$SDK/linux/wakeword"
DEPS="$HERE/deps"
REGISTRY="https://components-file.espressif.com/components"

# dir|name|version|archive|sha256 (pins copied from build.sh)
ARCHIVES=(
  "executorch|pytorch/executorch|1.6.0-dev.20261112|pytorch__executorch-v1.6.0-dev.20261112.zip|7885747a7a47fe81b72f52b52884c122439a3304b117d0774dc05af3e03ba312"
  "esp-nn|espressif/esp-nn|1.5.0|espressif__esp-nn-v1.5.0.zip|50bdc2b89b54c1fae5d308a5961bb7a261453bbcc4e384ff1c696dea7514e1ce"
  "esp-micro-speech-features|esphome/esp-micro-speech-features|1.2.3|esphome__esp-micro-speech-features-v1.2.3.zip|052a8f32e7a82f49593bfdc067638a8cee6542443726d1a7e5b01b3bd9d67eac"
)

die() { printf 'wake-word build failed: %s\n' "$*" >&2; exit 1; }

fetch_deps() {
    local entry dir name version file sha actual
    [[ -d $WW ]] || die "SDK not found at $SDK (set MUSE_SDK)"
    for entry in "${ARCHIVES[@]}"; do
        IFS='|' read -r dir name version file sha <<<"$entry"
        mkdir -p "$DEPS/$dir"
        if [[ ! -f $DEPS/$dir/$file ]]; then
            printf 'Downloading %s %s\n' "$name" "$version"
            curl -fsSL --retry 3 -o "$DEPS/$dir/$file.part" "$REGISTRY/$name/$version/$file" ||
                die "couldn't download $name $version"
            mv -- "$DEPS/$dir/$file.part" "$DEPS/$dir/$file"
        fi
        actual=$(shasum -a 256 -- "$DEPS/$dir/$file" | awk '{print $1}')
        [[ $actual == "$sha" ]] || die "$file doesn't match its SHA-256 (got $actual); not unpacking"
        if [[ ! -f $DEPS/$dir/src/.unpacked-$sha ]]; then
            mkdir -p "$DEPS/$dir/src"
            unzip -q -o "$DEPS/$dir/$file" -d "$DEPS/$dir/src"
            : > "$DEPS/$dir/src/.unpacked-$sha"
        fi
    done
    ET="$DEPS/executorch/src"
    NN="$DEPS/esp-nn/src"
    MF="$DEPS/esp-micro-speech-features/src"
}

MAXJ=$(sysctl -n hw.ncpu 2>/dev/null || echo 2)
pids=()
failed=0
n=0
compile() {
    local lang=$1 src=$2; shift 2
    local obj
    obj="$OBJ/$(printf '%s' "$src" | shasum -a 256 | cut -c1-12)-$(basename "$src").o"
    if [[ $lang == c++ ]]; then
        "$CXX" "${TARGET_FLAGS[@]}" "${COMMON[@]}" "${CXXONLY[@]}" "$@" -c "$src" -o "$obj"
    else
        "$CC" "${TARGET_FLAGS[@]}" "${COMMON[@]}" -std=c11 "$@" -c "$src" -o "$obj"
    fi
}
add() {
    compile "$@" &
    pids+=("$!")
    n=$((n + 1))
    if (( ${#pids[@]} >= MAXJ )); then
        wait "${pids[0]}" || failed=1
        pids=("${pids[@]:1}")
    fi
}

# Compiles the engine (everything build.sh compiles) into $OBJ/*.o.
compile_engine() {
    local f line
    local et_srcs=()
    while IFS= read -r line; do et_srcs+=("$line"); done < <(
        sed -n '/^set(ET_CORE_SRCS/,/^)/p' "$ET/et_generated.cmake" | grep -o '"src/[^"]*"' | tr -d '"')
    local ncore=${#et_srcs[@]}
    while IFS= read -r line; do et_srcs+=("$line"); done < <(
        sed -n '/^set(ET_ESPNN_SRCS/,/^)/p' "$ET/et_generated.cmake" | grep -o '"src/[^"]*"' | tr -d '"')
    (( ncore > 10 && ${#et_srcs[@]} - ncore == 3 )) || die "unexpected ExecuTorch source lists"

    COMMON=(-O2 -fPIC -ffunction-sections -fdata-sections -DNDEBUG -w)
    ETDEF=(-DC10_USING_CUSTOM_GENERATED_MACROS -DET_USE_BUILTIN_FUNCTION_NAME=0
           -DFLATBUFFERS_MAX_ALIGNMENT=1024 -DET_ENABLE_PROGRAM_VERIFICATION=1
           -DET_LOG_ENABLED=0 -DET_MIN_LOG_LEVEL=Error)
    CXXONLY=(-std=c++17 -fno-exceptions -fno-rtti -fno-threadsafe-statics)
    INC_ET=(-I"$ET/include" -I"$ET/priv_include")
    INC_NN=(-I"$NN/include" -I"$NN/src/common")
    INC_MF=(-I"$MF/include")

    for f in "${et_srcs[@]}"; do
        add c++ "$ET/$f" -I"$WW/host" "${INC_ET[@]}" "${INC_NN[@]}" "${ETDEF[@]}"
    done
    add c++ "$WW/host/et_pal.cpp" "${INC_ET[@]}" "${ETDEF[@]}"
    for f in "$NN"/src/*/*_ansi.c "$NN"/src/convolution/esp_nn_conv_opt.c \
             "$NN"/src/convolution/esp_nn_depthwise_conv_opt.c "$NN"/src/softmax/esp_nn_softmax_opt.c \
             "$NN"/src/common/esp_nn_multicore.c; do
        add cc "$f" -I"$WW/host" "${INC_NN[@]}" -DCONFIG_NN_OPTIMIZED=1
    done
    for f in "$MF"/src/*.c; do
        add cc "$f" "${INC_MF[@]}" -I"$MF/src"
    done
    add cc "$WW/ww_frontend.c" -I"$WW" -I"$WW/include" "${INC_MF[@]}" -ffp-contract=off
    add cc "$WW/ww_detector.c" -I"$WW" -I"$WW/include"
    add c++ "$WW/ww_runner_espnn.cpp" -I"$WW" -I"$WW/include" "${INC_ET[@]}" "${ETDEF[@]}"
    add cc "$LNX/ww_resample.c" -ffp-contract=off
    # The model, embedded 16-aligned as in the firmware.
    local pte="$WW/models/hey_muse.pte"
    sed -e "s|@HEY_MUSE_PTE_PATH@|$pte|" -e "s|@HEY_MUSE_PTE_LEN@|$(stat -f %z "$pte")|" \
        "$PTE_TEMPLATE" > "$OBJ/hey_muse_pte.S"
    add cc "$OBJ/hey_muse_pte.S"
}

finish_compiles() {
    local pid
    for pid in "${pids[@]}"; do
        wait "$pid" || failed=1
    done
    pids=()
    (( ! failed )) || die "compilation failed"
    printf 'Compiled %d files\n' "$n"
}
