# Bounded whole-photo refined preview

The optional ABI 1 entry points `nativeRenderRefinedBitmap` and
`nativeRenderRefinedLinearBitmap` accept at most 1536 on each axis for ordinary preview.
Explicit zoom requests retain their separate 2048 and 3072 limits. They retain
ordinary preview JSON and sRGB RGBA8 output. Existing preview caps, budget
checks, 512 quick frames, export/detail APIs and 33-cube calibration are unchanged.

The high-resolution route requires healthy GPU execution and, when enabled,
shared whole-photo AE. Admission or execution failure returns an error and leaves
the lower-resolution preview to the caller. There is no high-resolution CPU
fallback. Cancellation generations and process GPU quarantine are checked before
allocations, between batches, and before/after output commit.

## Live allocation accounting

The initial tile must fit the existing `gpu_export::tile_plan` limits. Plan ABI 2
uses the maximum clipped expansion on each axis, including one-sided halos at
the edges. For ordinary frames a balanced grid can replace that plan only
within its peak bound, expanded work and tile count. The Kotlin verifier
independently enumerates the intervals and recomputes all charges.

Within the unchanged 128–512 MiB budget, the renderer reserves the following
memory for each active frame.


- 96 MiB fixed pipeline/driver allowance.
- 272 bytes per expanded tile pixel including the donor slot.
- Full global-field peak from `gpu_diffusion_working_bytes`, plus field metadata.
  Actual retained field capacities are checked before main rendering.
- 60 bytes per full-frame pixel. Native f32 input and output use 24 bytes.
  Preview GPU scanner blur and unsharp add 12 bytes each per expanded tile
  pixel, conservatively charged against the full frame. The remaining 12 bytes
  per full-frame pixel provide conversion/allocation lifecycle slack.
- Actual external source bitmap stride × height, or direct-buffer capacity,
  plus destination bitmap stride × height. These remain live during JNI and
  are charged in addition to the 60-byte reservation.

The preflight rejects impossible fixed/full-frame reservations before JNI copies
input. Main tile/global-field planning happens before field or tile allocation.
The renderer never widens the full frame to an f64 ImageBuf.
A previous low-resolution stage-cache entry remains separately charged and is
never borrowed or republished. Prepared spectral assets also retain their existing
separate cache accounting.

The tiled method uses GPU gamut and ordinary preview post-scan order, unlike the
CPU-gamut export/detail method. BandContext enables phase-local GPU scratch
retirement without changing the shader order. Full-grid pitch, absolute grain
coordinates, composed halos, global highlight maximum and global diffusion fields
are maintained. No per-tile exposure measurement occurs.

## Reusing a completed stage

The independent `refinedPreviewCacheAbi=1` capability allows one optional
passive lease of at most 27 MiB. Both the passive owner and the active plan
must admit reuse. Plan ABI 2 includes `cacheReserveBytes` in the peak.
A stored surface costs 12 bytes per pixel plus 64 KiB per entry for bookkeeping.
Negative tiles include their full overlapping margins. If that would exceed
the budget, only the full-image linear cache is considered. With no room, no
identity, pre-imaging, or a zoom request, rendering proceeds without the cache.

The key covers the actual input bits, source and mapping revision, data
revision, camera metering and settings, media, seed, output profile, and exact
tile geometry. The two reusable controls are print exposure and final
brightness. The print stage always uses current calibration. A change in
profile assets also clears the entry. The GPU checks the device and each
tile rectangle before replay. Camera diffusion fields can be omitted only on
a verified post-grain replay. Enlarger diffusion uses the linear cache only.

- `off` runs without retained stages. `miss` may capture one completed stage.
- `negative` reuses post-grain f32 density before printing. A brightness-only
  change uses the replay to switch to a pre-brightness RGB surface. The GPU
  planes are released before allocating the linear surface.
- `brightness` reuses raw f32 RGB, performing the same output-space conversion
  and f64 exposure before RGBA encoding. This is the only valid zero-submit
  result. A subsequent print change requires a fresh negative.

Cancellation suppresses late publication. On eviction, the epoch changes
before the passive lease is released. In-flight work remains accounted for
by its own plan. Scratch surfaces may be recycled only within the main pass
after their last GPU use has completed.

## Timing

The `refinedPlan` stage counters are per-frame deltas of worker-local
submit-to-map wall times in microseconds. Each batch is attributed to the
stage that ends it. These timings include synchronization and driver time.
`readbackUs` covers host-side readback and cleanup. `keyUs` covers cache
admission and identity work. On an explicit slider release the editor records
`previewReleaseToDrawMs` only for an observed matching refined draw.

## Verification targets

- `film-engine --lib mobile::refined::plan` covers clipping and non-increasing work.
- `film-engine --lib mobile::refined::cache` covers identity, cancellation and
  lease regrant. The ignored Vulkan test uses `FILMROOM_REQUIRE_GPU_SMOKE=1`
  and compares warm and cold results at f32 and RGBA8 precision.

- `film-engine --lib mobile::refined::tests`: dimensions, old cap preservation,
  external-buffer/overflow accounting, budget/halo admission and AE guards.
- `spektrafilm-core --lib preview_tile_keeps_gpu_gamut_and_rejects_missing_ae_or_cancel`:
  verifies the GPU-gamut flag and pre-dispatch cancellation/shared-AE rejection.
- `spektrafilm-core --test gpu_rectangular refined_preview_tiles_match_ordinary_whole_gpu_preview`
  with `precision-f64,wgpu-backend` and `FILMROOM_REQUIRE_GPU_SMOKE=1`:
  compares ordinary same-grid whole preview to tiled and full-tile GPU gamut;
  square, landscape, portrait/direct and reversal/diffusion cases include scanner,
  highlight, DIR, shared AE and cancellation checks.

Source presence is not evidence these tests passed. Validation results must be
recorded separately for the exact checkout/build.
