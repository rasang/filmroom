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

## Admission and live allocation accounting

A 3072 request first checks the minimum full-frame charge. On libraries with
`zoomPlanAbi=1`, the worker probes the actual halo, global fields and GPU binding
limits before decoding a new source. A definite rejection leaves a completed
2048 frame available. Render admission still checks the real input, strides and
capacities. Zoom-out hides the result immediately. A matching photo revision,
settings and aspect may reuse it for three seconds. Pressure, export, changing
photos and leaving the foreground revoke the relevant leases.

A read-only direct `LinearPreview` stays pinned and immutable through the
synchronous refined JNI call. The sole writable owner finishes constructing it
before publication. JNI checks position, capacity, limit, native byte order
and alignment. The scoped f32 borrow ends before writing the destination.
Writable input, editor and picker calls still make their own copy. Every
route charges the full external buffer and validates all input samples.

The active budget remains 128–512 MiB. The initial admission uses
`gpu_export::tile_plan`. Plan ABI 3 gives the prepass and main grids separately.
Both Rust and Kotlin count the largest clipped expansion and actual overlap of
each grid. The prepass retains its reduction order. Only completed fields enter
the main pass, which may rebalance the grid within its admitted tile bound.
Absolute grain coordinates, pitch, full-image metering, highlight maximum and
spatial support always refer to the whole grid.

The fixed charge in each phase is 96 MiB plus the actual external source and
destination bytes. Add the largest of the three phase charges below.

| Phase | Additional memory in bytes |
| --- | --- |
| Field construction | 60 × image pixels + peak construction fields + 272 × largest expanded prepass tile |
| Rendering | 36 × image pixels + retained fields + 296 × largest expanded main tile + reserved negative planes and entry metadata |
| Final conversion | 60 × image pixels + total retained stage reservation |

The 36 bytes cover native input and output plus allocation slack. Scanner
blur and unsharp need two more RGB planes per expanded tile, included in
296. Field construction reserves up to 192 bytes per small-grid pixel.
The main stage reserves up to 36 for the retained field, upload and GPU copy.
For a single in-memory camera field at 2048, the full host capacity remains
charged. The upload and GPU buffer each use the largest bilinear crop of the
already selected tiles. This adjustment cannot enlarge a tile or admit
a grid that failed the original preflight.
Both include the relevant PSF and field metadata. The second full-image
surface can be captured only after the final fence and tile-pool drop.
The quick preview, decoded source, displayed bitmap and prepared assets
retain their own separate charges.

## Reusing completed stages

`refinedPreviewCacheAbi=2` permits one pressure-revocable lease per engine.
The maximum is 52 MiB for the ordinary frame and 104 MiB at 2048. Smaller
leases can keep a subset. At 3072 or with pre-imaging there is no stage
capture. Admission requires both a passive lease and a sufficient active
plan. The Android verifier checks the actual lease and exact per-stage sizes
including 64 KiB per entry for bookkeeping.

- `off` runs without retained stages. A `miss` can populate one or more stages.
- `negative` replays immutable post-grain f32 density tiles, including their
  overlapping margins. It recalculates the print using current calibration.
- `brightness` reuses the pre-brightness RGB and applies the original color
  conversion and f64 exposure. It is the sole valid zero-submit mode. The
  negative remains available for the next print change if both fit.
- `optics` reuses only the camera scatter field and global highlight maximum.
  The new strength is mixed before processing the film, grain, print and
  scan anew. A print diffusion field cannot use this shortcut.

The key includes actual input bits, mapping and data revision, camera
metering and settings, media, seed, profile, driver and both tile grids.
The camera field additionally checks the exact blur grid, sigmas and
coefficients. A changed asset revision clears the entry. Post-grain replay
requires matching GPU device and tile rectangles. The owner rechecks the
lease epoch after hashing and before publication. Pressure can revoke
passive ownership while an in-flight frame remains fully charged.

## GPU submissions

For multiscale preview tiles of at most 1,048,576 pixels, short optical
kernels can share a fence every three blur jobs. Bounded DIR work can share
the existing outer DIR fence. Simple print and scan lookups can share the
final map when both grids are used and no intervening owner needs retirement.
Physical reflections, large kernels and incompatible settings retain their
original boundaries. The shader order and scratch retirement points are
unchanged. Export and quick preview use their existing schedules.

## Timing

The `refinedPlan` stage counters are per-frame deltas of worker-local
submit-to-map wall times in microseconds. Each batch is attributed to the
stage that ends it. These timings include synchronization and driver time.
`readbackUs` covers host-side readback and cleanup. `keyUs` covers cache
admission and identity work. `prepassUs` measures field construction or reuse.
It overlaps the stage counters. On an explicit slider release the editor records
`previewReleaseToDrawMs` only for an observed matching refined draw.

## Verification targets

- `film-engine --lib mobile::refined::plan` covers clipping and non-increasing work.
- `film-engine --lib mobile::refined::cache` covers identity, cancellation and
  lease regrant. The ignored Vulkan tests use `FILMROOM_REQUIRE_GPU_SMOKE=1`
  and compare warm and cold results at f32 and RGBA8 precision.
- `spektrafilm-gpu --lib preview` checks the bounded schedule, output bits,
  protected scratch lifetimes, device replay and cancellation.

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
