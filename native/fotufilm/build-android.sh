#!/usr/bin/env bash
# Build the always-Vulkan Fotufilm backend and its matching calibration assets.
set -euo pipefail

repo=$(cd "$(dirname "$0")/../.." && pwd)
native="$repo/native/fotufilm"
work=${FILMROOM_FOTUFILM_WORK:-"$repo/build/fotufilm"}
ndk=${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK r27c}
ndk_tools="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
jobs=${FILMROOM_FOTUFILM_JOBS:-4}
mkdir -p "$work"
work=$(cd "$work" && pwd)

fotu_ref=1d8ce722216e5a15d4a5acc0ee8e3526b4382c1e
halide_ref=58868f0c7106f8e1214c8ae14f55e3157659b8e0
port_ref=b17e73b4f1189ab2163e56414e5f6090236bfd7d

download() {
    local url=$1 hash=$2 path=$3
    if [[ -f "$path" ]] && printf '%s  %s\n' "$hash" "$path" | sha256sum --check --status; then
        return
    fi
    curl --fail --silent --show-error --location --retry 3 --max-time 300 "$url" -o "$path.part"
    printf '%s  %s\n' "$hash" "$path.part" | sha256sum --check
    mv "$path.part" "$path"
}

unpack() {
    local archive=$1 directory=$2
    if [[ ! -e "$directory/.unpacked" ]]; then
        mkdir -p "$directory"
        tar -xzf "$archive" --strip-components=1 -C "$directory"
        touch "$directory/.unpacked"
    fi
}

download "https://codeload.github.com/DhaliwalX/fotufilm-engine/tar.gz/$fotu_ref" \
    e4011d76a1d41febe7103d7677455c5e7af86500f616b36baa654102b9efa7af "$work/fotufilm.tar.gz"
download "https://codeload.github.com/SAINTTaiYi/SpektraLab-Android/tar.gz/$port_ref" \
    d37c2d5afbe0e9034a556ddb77035684fa79eb97068cb4310b240a2d23ec98ec "$work/port.tar.gz"
download "https://github.com/SAINTTaiYi/SpektraLab-Android/releases/download/v1.7.4t/SpektraLab-1.7.4t-arm64-v8a.apk" \
    5f09107f28e0b83bc415d085dbe621bcfe83723fad5b33d74ea92a38a7d2974c "$work/calibration.apk"
fotu="$work/fotufilm-$fotu_ref"
unpack "$work/fotufilm.tar.gz" "$fotu"
mkdir -p "$work/port"
tar -xzf "$work/port.tar.gz" --strip-components=1 -C "$work/port"
patch --batch --forward -d "$work/port" -p1 < "$native/host.patch"

if [[ -z "${HALIDE_ROOT:-}" ]]; then
    llvm=${LLVM_ROOT:-/usr/lib/llvm-21}
    HALIDE_ROOT="$work/halide-install"
    if [[ ! -f "$HALIDE_ROOT/lib/libHalide.so" ]]; then
        download "https://codeload.github.com/halide/Halide/tar.gz/$halide_ref" \
            d3e1c6de2ebc5b46322f07d30d41db910a31bddc0e0b5a5015f457bd7795f907 "$work/halide.tar.gz"
        halide="$work/halide-$halide_ref"
        unpack "$work/halide.tar.gz" "$halide"
        if [[ ! -f "$halide/.vulkan-patches" ]]; then
            for patch_name in halide-vulkan-strict-float halide-vulkan-bool-uniforms halide-vulkan-allocation-padding halide-vulkan-readback-staging; do
                patch --batch --forward -d "$halide" -p1 < "$fotu/tools/$patch_name.patch"
            done
            touch "$halide/.vulkan-patches"
        fi
        if [[ ! -f "$halide/.filmroom-vulkan-driver" ]]; then
            patch --batch --forward -d "$halide" -p1 < "$native/vulkan-driver.patch"
            touch "$halide/.filmroom-vulkan-driver"
        fi
        cmake -G Ninja -S "$halide" -B "$work/halide-build" \
            -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_LIBDIR=lib -DHalide_LLVM_ROOT="$llvm" \
            -DHalide_LLVM_SHARED_LIBS=ON -DHalide_WASM_BACKEND=OFF \
            -DWITH_TESTS=OFF -DWITH_TUTORIALS=OFF -DWITH_DOCS=OFF -DWITH_UTILS=OFF \
            -DWITH_AUTOSCHEDULERS=OFF -DWITH_PYTHON_BINDINGS=OFF -DWITH_SERIALIZATION=OFF
        cmake --build "$work/halide-build" --parallel "$jobs"
        cmake --install "$work/halide-build" --prefix "$HALIDE_ROOT"
    fi
fi

aot="$work/aot"
mkdir -p "$aot"
halide_inc="$HALIDE_ROOT/include"
halide_lib="$HALIDE_ROOT/lib"
vulkan_tree="$work/vulkan-source"
src="$vulkan_tree/Sources/FotufilmHalide"
mkdir -p "$src" "$vulkan_tree/tools"
cp -a "$fotu/Sources/FotufilmHalide/." "$src/"
cp "$fotu/tools/generate_halide_ios.cpp" "$vulkan_tree/tools/"
patch --batch --forward --no-backup-if-mismatch -d "$vulkan_tree" -p1 < "$native/vulkan-schedule.patch"
vulkan_src="$work/FotufilmHalideVulkan.cpp"
cp "$src/FotufilmHalideLinux.cpp" "$vulkan_src"
patch --batch --no-backup-if-mismatch "$vulkan_src" < "$native/vulkan-host.patch"
c++ -std=c++17 -O2 -I"$halide_inc" -I"$src/include" "$vulkan_tree/tools/generate_halide_ios.cpp" \
    -L"$halide_lib" -Wl,-rpath,"$halide_lib" -lHalide -lpthread -o "$aot/generate"
# Variant indices are pinned to the upstream generator above.
shader_dumps=$(mktemp -d "$aot/spirv.XXXXXX")
trap 'rm -rf -- "$shader_dumps"' EXIT
(
    cd "$shader_dumps"
    printf '%s\n' 14 15 | xargs -P 2 -I{} env HL_SPIRV_DUMP_FILE="variant-{}.spv" \
        "$aot/generate" "$aot" --android-vulkan --prefix=fotufilm_aot_vulkan_ --variant={}
)
python3 "$native/compile-vulkan-shaders.py" "$shader_dumps" "$aot/compatible-shaders.cpp" \
    "$ndk/shader-tools/linux-x86_64"
"$aot/generate" "$aot" --android-vulkan --prefix=fotufilm_aot_ --extras
for name in color_float monochrome_float; do
    test -s "$aot/fotufilm_aot_vulkan_$name.a"
done

out="$repo/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$out"
"$ndk_tools/aarch64-linux-android29-clang++" \
    -std=c++17 -O2 -ffp-contract=off -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections \
    -DFOTUFILM_HALIDE_ANDROID_AOT=1 -include "$native/variants.h" \
    -I"$native" -I"$src" -I"$src/include" -I"$halide_inc" -I"$aot" \
    -I"$fotu/Sources/CFotufilmCodecs/include" \
    "$native/render.cpp" "$native/jni.cpp" "$vulkan_src" "$aot/compatible-shaders.cpp" \
    "$work/port/app/src/main/cpp/fotufilm/host.cpp" \
    "$aot"/fotufilm_aot_*.a \
    -shared -static-libstdc++ -Wl,-z,defs,-z,max-page-size=16384,--gc-sections \
    -l:libjnigraphics.so -llog -ldl -lm -o "$out/libfilmroom_fotufilm.so"
"$ndk_tools/llvm-strip" --strip-debug "$out/libfilmroom_fotufilm.so"
if "$ndk_tools/llvm-readelf" -d "$out/libfilmroom_fotufilm.so" | grep -qiE 'swift|Foundation'; then
    echo "Unexpected runtime dependency in Fotufilm" >&2
    exit 1
fi

generated="$repo/app/build/generated/fotufilmAssets"
python3 "$native/prepare-assets.py" "$work/calibration.apk" "$generated"
licenses="$generated/licenses/fotufilm"
mkdir -p "$licenses"
cp "$fotu/LICENSE" "$licenses/Fotufilm-Apache-2.0.txt"
cp "$fotu/NOTICE" "$licenses/Fotufilm-NOTICE.txt"
cp "$fotu/licenses/FILM-PROFILES.txt" "$licenses/FILM-PROFILES.txt"
cp "$work/port/AI-NOTICE.md" "$licenses/SpektraLab-Android-NOTICE.md"
cp "$work/port/LICENSE" "$licenses/SpektraLab-Android-GPL.txt"
if [[ -f "$HALIDE_ROOT/share/licenses/Halide/LICENSE.txt" ]]; then
    cp "$HALIDE_ROOT/share/licenses/Halide/LICENSE.txt" "$licenses/Halide-LICENSE.txt"
else
    download "https://raw.githubusercontent.com/halide/Halide/$halide_ref/LICENSE.txt" \
        f8dfa0ece6635d3c5b8c65120e6c3aa94a80df77e023f24df35570b70f79ebfc "$work/halide-LICENSE.txt"
    cp "$work/halide-LICENSE.txt" "$licenses/Halide-LICENSE.txt"
fi
cp "$native/NOTICE.txt" "$licenses/NOTICE.txt"
touch "$generated/.complete"
