#!/usr/bin/env bash
# Run from a source checkout with the same Android SDK and approved effect
# assets as a release build. The default gate is also run by packageRelease.
# --vulkan additionally needs a host Vulkan adapter and the bundled native data.
set -euo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"
mode=${1:---host}
case "$mode" in
  --host|--vulkan) ;;
  *) echo "usage: bash native/run-preview-regression.sh [--host|--vulkan]" >&2; exit 2 ;;
esac
gradle_host() {
  if [[ -n ${GRADLE_BIN:-} ]]; then "$GRADLE_BIN" "$@"; else bash ./gradlew "$@"; fi
}
gradle_host :app:verifyPreviewContinuity
# The linked 120 atlas is a checkout fixture. Validate the active independent
# material, direct negatives and 135 crop separately from those archived pixels.
gradle_host :app:testDebugUnitTest \
    --tests dev.filmroom.MediumFormatCurrentParityHostTest \
    --tests dev.filmroom.Fixed135CompositionHostTest \
    --tests dev.filmroom.border.IndependentNegativeBorderHostTest \
    --tests dev.filmroom.border.IndependentBorderArtworkHostTest.everyPackagedTemplateResolvesWithARealPhotoAperture
cd native
export CARGO_TARGET_DIR=${CARGO_TARGET_DIR:-"$PWD/target"}
export RAYON_NUM_THREADS=${RAYON_NUM_THREADS:-4}
# Exercise the ungated CPU fallback separately from the required GPU adapter.
env -u FILMROOM_REQUIRE_GPU_SMOKE cargo test --locked -p film-engine --features precision-f64 \
    --test preview_export_parity --test omitted_media_stream -- --test-threads=1
[[ $mode == --vulkan ]] || exit 0
export FILMROOM_REQUIRE_GPU_SMOKE=1
features=precision-f64,adreno-gpu
cargo test --locked -p spektrafilm-core -p spektrafilm-gpu -p spektrafilm-model \
    --features spektrafilm-core/wgpu-backend,spektrafilm-core/precision-f64 --lib -- \
    --include-ignored --test-threads=1 preview_front oversize_unbounded_front prepared_preview \
    preview_completion_slot original_camera_check prepared_front gaussian_session hd_ scattered_components \
    original_point_span real_gpu_original_region_cropped dir_window_matches_uncropped preview_box \
    preview_camera preview_halation_axis preview_exact_boxes core_session preview_core_gaussian \
    real_gpu_preview_print_linear real_gpu_preview_front_global
cargo test --locked -p film-engine --features "$features" --lib -- --test-threads=1 \
    detail:: mobile::refined:: refined_source:: wide_preview:: preview_experiment::
cargo test --locked -p film-engine --features "$features" --test preview_export_parity \
    --test omitted_media_stream -- --include-ignored --test-threads=1
# Include the full 50 MP proof, dual-diffusion grid, real seams, reuse,
# cancellation/reentry and 3072 tests. Never substitute a timing-only test.
cargo test --locked -p film-engine --features "$features" --lib -- --ignored --test-threads=1 \
    detail::gpu::tests::real_gpu detail::format_matrix::real_gpu mobile::refined::
cargo build --locked -p film-engine --features "$features" --lib
export FILMROOM_HOST_JNI_DIR="$(cd "$CARGO_TARGET_DIR/debug" && pwd)"
export FILMROOM_DETAIL_DATA="$PWD/data" FILMROOM_REQUIRE_DETAIL_GPU=1
cd "$root"
gradle_host -I tools/host-jni/real-queue.init.gradle :app:testDebugUnitTest --rerun \
    --tests dev.filmroom.engine.RealOwnedDetailHostTest
