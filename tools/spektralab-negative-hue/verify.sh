#!/usr/bin/env bash
set -euo pipefail
root="$(cd -- "$(dirname -- "$0")" && pwd)"
: "${SPK_SOURCE:?pinned SpektraLab source checkout}"
: "${SPK_BUILD:?pinned build directory including engine/spektralab_engine.so and resources/vulkan}"
SPK_TABLES="${SPK_TABLES:-$root/fixtures}"
: "${SPK_VULKAN_HEADERS:?path ending in Vulkan-Headers/include}"
expected=8c8a8802ad4a09e55e679a3f1262ceec449f8ba2
[[ "$(git -C "$SPK_SOURCE" rev-parse HEAD)" == "$expected" ]]
git -C "$SPK_SOURCE" diff --quiet "$expected" -- engine/tests/gpu_vulkan_negative_hue.cpp engine/src/shaders/vulkan/spk_negative_hue.comp
(cd "$SPK_TABLES" && sha256sum -c "$root/FIXTURE_SHA256SUMS")
cd "${1:-$root}"
c++ -std=c++20 -O2 -ffp-contract=off "$root/oracle.cpp" \
 -I"$SPK_SOURCE/engine/tests" -I"$SPK_SOURCE/engine/src" -I"$SPK_SOURCE/engine/include" \
 -I"$SPK_SOURCE/engine/third_party/volk" -I"$SPK_VULKAN_HEADERS" \
 -Wl,-rpath,"$SPK_BUILD/engine" "$SPK_BUILD/engine/spektralab_engine.so" -ldl -o oracle
"${RUSTC:-rustc}" --edition 2021 -O "$root/verify.rs" -o verify
./oracle "$SPK_BUILD/engine/resources/vulkan" "$SPK_TABLES/kodak_portra_400nc.bin" "$SPK_TABLES/fujifilm_eterna_250d.bin"
./verify synthetic.fixture band_double_gate.fixture zero_exposure.fixture portra400nc.fixture eterna250d.fixture
