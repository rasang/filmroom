# Bounded whole-photo refined preview

The optional ABI 1 entry points `nativeRenderRefinedBitmap` and
`nativeRenderRefinedLinearBitmap` accept at most 1536 on each axis for ordinary preview.
Explicit zoom requests retain their separate 2048 and 3072 limits. They retain
ordinary preview settings and sRGB RGBA8 output. The 512 quick path, export
limits and 33-cube calibration are unchanged.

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
capacities. An eligible still at fit can keep the matching higher-resolution
frame visible. With the idle upgrade disabled, zoom-out hides it and permits
three seconds of warm reuse. Pressure, export, changing photos and leaving
the foreground revoke the relevant leases. A 3072 input retires after its
borrow, independently of the displayed bitmap.

The fit upgrade waits for a completed 1536 base and 650 ms of quiet. A pinch
requests 2048 after 250 ms of settling, then 3072 at 2x. These operations
borrow an idle worker and cannot queue behind a foreground request. A busy
worker permits two delayed retries. Cancellation advances the generation of
the independent zoom handle. The generation captured before registration is
checked at JNI entry, so a late start cannot miss cancellation.
Automatic 2048 work, extended 3072 work and original-grid detail check for
a further 259 MiB of spare capacity for the next interactive frame. The
check includes a possible stage candidate and safety margin. The ledger
does not charge the spare twice.

A read-only direct `LinearPreview` stays pinned and immutable through the
synchronous refined JNI call. The sole writable owner finishes constructing it
before publication. JNI checks position, capacity, limit, native byte order
and alignment. The scoped f32 borrow ends before writing the destination.
Writable input, editor and picker calls still make their own copy. Every
route charges the full external buffer and validates all input samples.

On a large linear source the native reader interpolates two little-endian
float rows into that private buffer. It uses the same clamped sample centres,
float operation order and finite-output checks as LinearSpool. It polls the
job every eight output rows and before handoff. Only missing native support
selects the previous Kotlin path. A read error or cancellation discards the
unpublished destination. The same reader serves metering and interactive
linear grids with a requested edge of at least 256 and at least 32,768
output pixels. Export and history decoding are unchanged.

When a zoom gesture reaches the first eligible scale, the independent zoom
engine may use the gesture and the 250 ms settle interval to read the 2048
linear RAW input. The operation requires an idle reservation, an empty source
slot and a matching revision. The actual zoom render takes the same mutex and
can borrow the result once ready. Other foreground work can preempt the read.
Source replacement, pressure, lifecycle changes and timeout cancel it.
Platform bitmap decodes and pre-imaging borders retain their on-demand path.

Ordinary work keeps the 128–512 MiB budget. Only an explicit maximum
zoom request with `zoomBudgetAbi=1` can use 768 or 1024 MiB. The two tiers
require at least 5 or 7 GiB total and 3 or 4 GiB available above the system
threshold, respectively. Low-RAM devices retain ordinary admission. A fresh
snapshot, live reservations and the actual GPU plan must all admit the work.
Extended plans limit an expanded tile to 1,048,576 pixels and prepay the
tile-local scanner planes.

When both ends negotiate `zoomStagedBudgetAbi=1`, a maximum zoom render can
also use 640 through 752 MiB in 16 MiB increments on a device with at least
5 GiB of RAM. Allow at most one quarter of free headroom and leave the
interactive reserve intact. Each grid at an intermediate tier must fit in
64 jobs and at most five times the full pixel count including halos.

Plan ABI 5 runs a pointwise camera prepass. A large camera field or a
2048 frame whose legacy budget cannot accommodate a 6 by 6 grid can use
this prepass while keeping the entire original halo for rendering.
For wide kernels it can also split at FilmLog. The physical kernel keeps
its full support, global coordinates and original signed channel weights.
The scanner uses the reduced halo only after the log is complete. Large
camera-only fields use padded tiles with the same filtering coefficients.

Plan ABI 4 reports 36 B/px for the front or print prepass because neither
uses the scanner planes. The main pass still pays for both scanner planes
per expanded tile and the final frame retains the full 60 B/px charge.
The client checks the maximum of these stages plus external buffers and
live caches. Plan ABI 3 continues to report separate grids and can declare
the smaller prepass reserve for dual diffusion.
Both Rust and Kotlin count the largest clipped expansion and actual overlap of
each grid. The pointwise camera prepass can regroup independent, complete
GPU boxes within that pixel limit. It keeps the summation order inside each
box and clips only at image edges. Highlight and print prepasses keep the
original grid. Only completed fields enter the main pass. At 2048 and in
extended 3072 plans the planner
also checks the transposed grid under the same binding and memory limits. It
uses it only for strictly fewer tiles without additional expanded work or
loss of an existing cache level. Image coordinates never transpose.
Absolute grain coordinates, pitch, full-image metering, highlight maximum and
spatial support always refer to the whole grid.

The fixed charge in each phase is 96 MiB plus the actual external source and
destination bytes. Add the largest applicable phase charge below.

| Phase | Additional memory in bytes |
| --- | --- |
| Field construction | Frame reserve × image pixels + peak construction fields + 272 × largest expanded prepass tile |
| Optional FilmLog | 24 × image pixels + retained fields + 224 MiB |
| Rendering | Render reserve × image pixels + retained fields + 296 × largest expanded main tile + reserved negative planes and entry metadata |
| Final conversion | 60 × image pixels + total retained stage reservation |

Frame reserve is 12 B/px for ABI 5, 36 B/px for ABI 4 or a negotiated
dual-filter prepass and 60 B/px otherwise. Render reserve is 24 B/px for
ABI 5 without FilmLog and 36 B/px otherwise. Scanner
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
retain their own separate charges. After the full stage lease succeeds,
the zoom engine may request a revocable 8 MiB lease for prepared spectral
data at 2048. It can reuse that preparation from a successful 3072 probe
through the matching render. A rejected probe leaves the 2048 result intact.

## Original-resolution visible region

`originalGridAbi=1` enables a separate GPU-only layer from 3x on an
untransformed still. A complete matching zoom frame remains visible during
preparation. The viewport must fit within 4,718,592 samples including its
gutter and 4096 per axis. Use the whole-photo meter and global optical
fields, full sensor geometry and absolute grain positions. The original
source stays leased through native drain. Failed original-grid admission
keeps the whole frame visible. It cannot switch to a differently sampled
grid or to a full-size CPU render.

The optional `originalGrid` result describes the native grid, proof rectangle
and halo. With `flexiblePatch`, a client can place a patch in absolute source
coordinates. Native code keys cached tiles by position and extent and checks
the expanded area again before rendering. A shifted patch crossing canonical
edges needs one render if it fits. Larger regions retain the canonical
subdivision and the 128-cell limit.

The prepass and proof still use at most 1,048,576 expanded pixels per job.
A successful compact proof with wide, accelerated reflection kernels may
advertise an `expandedPixelLimit` up to 1,310,720 for surrounding cells.
Reserve 96 MiB fixed plus the retained global fields, 332 bytes per expanded
pixel and at least 10% headroom on each storage binding. The existing
execution reservation never exceeds 512 MiB. A larger job rechecks compact
finish and optics eligibility and separates front and camera mix fences.

On a fresh view Android gives priority to the actual center and keeps its
original area bound. It can place wider surrounding rows and columns when
the saved misses outweigh any lost proof and the viewport, halo and pan
budgets allow it. A partial pan keeps the current grid even when the
new center falls in a wider cell. A jump with no overlap can re-anchor
the layout. One previous layout can reuse surviving bitmap entries
when the user returns. The 18 MiB cache charges the actual sample
size and pins accepted cells for the active viewport. A tight single output
remains available if the sum of all gutters exceeds that budget. The canvas
clips cores on the same global transform and bilinearly samples the gutter
without antialiasing bitmap outlines.

Original windows borrow packed input and return only core plus gutter.
Eligible paths limit optical work to the required FIR support and pack the
DIR finish window using global grain coordinates. Heavy or nonlocal effects
keep their full support and cancellation boundaries. No changes to the
interactive preview tiers, export policy or memory ceiling are required.

### Reusing work during deep zoom

A continued inward pinch above 2x can lend the idle slot to a linear
original while the matching base is displayed. A prediction alone keeps a
running 2048 render. A validated visible inward pinch may interrupt it,
wait for drain and take over the slot. The controller gives a prediction
on 2048 up to 768 ms to finish
after motion stops and drains it before resuming 3072. Only an eligible
visible demand at 3x or higher can display original pixels.
A settled 3072 frame with a leased linear source can prepare an original-grid
context before the visible region fits. The camera boxes, proof, meter and
grain phase all use the original grid. A real request can join an in-flight
build. Once the viewport has been drawn, Android can request up to eight
adjacent cells sequentially under the existing idle lease. Foreground work
can preempt either operation. Keep the reservation until native completion.

For bounded pointwise camera boxes above 3072, include a short partial
right column in a full-width strip when reducing the strip height by whole
box rows pays for the padded width. Each box keeps its tap order. Contiguous
reads check cancellation and finite values every 512 KiB. Original cells
can move one previous source window in place and read the missing strips,
including both sides of a wider patch. Move intersecting rows towards
lower addresses in ascending order and towards higher addresses in reverse
order before filling any gaps. Charge capacity to at most half the CPU stage
cache. A failed read or cancelled computation discards the active window.

The patch-only camera prepass may overlap the next full-width strip
with GPU execution. Charge an extra CPU input and a primary or staging
buffer at 24 B/px plus 1 MiB to an unused stage cache. The reader joins
before tile caching starts. Only the render thread submits GPU work.
The initial proof retains serial reads and full pointwise bindings.
For eligible fills the log, sensitometry and DIR matrix passes
use the aligned enclosing RGB span of the optical window. All spatial
filters retain their full support, pitch and phase.

The original-grid V4 algorithm opts into the export optical model during
the field pass, proof and all subsequent patches. Wide reflections use
the same variance compensation, tent filter and global phase as export.
Successive blurs with a common source and scale can share a reduced input
within a dispatch sequence. Its aligned range must fit after the vertical
output in the same allocation. Compact reconstruction covers the downstream
DIR support, including the bilinear taps. The final output stays on the
original pixel grid. Whole-frame tiers retain their own rendering policy.

For a bounded stack, the density fence covers the preceding optical passes.
The limit accounts for rounded workgroups, filter taps, reduction and
reconstruction. DIR and final readback still have separate completion
checks. The original lease can reuse up to five completed GPU working
planes and 192 KiB of immutable parameters across synchronous calls. Only
storage moves between workers. Thread-local guards, maps, pending commands
and negatives never cross the call boundary. A partial or failed GPU scope
cannot return its scratch. Cache clearing and teardown drop retained storage.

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
Large frames use three ordered SHA-256 digests over all input bytes and a
length-bound digest of those parts for the in-process lookup. The same
partitioning applies on single-threaded devices. Two shared CPU helpers
with 512 KiB stacks inside the fixed reserve can assist that pass and the
strided display conversion. All work joins before the buffer is released.
The camera field additionally checks the exact blur grid, sigmas and
coefficients. A changed asset revision clears the entry. Post-grain replay
requires matching GPU device and tile rectangles. The owner rechecks the
lease epoch after hashing and before publication. Pressure can revoke
passive ownership while an in-flight frame remains fully charged.

## GPU submissions

For multiscale preview tiles of at most 1,048,576 pixels, short optical
kernels can share a fence every three blur jobs. Bounded DIR work can share
the existing outer DIR fence. A bounded camera scatter mix can share the
front submission. The camera completion fence still precedes retirement.
Simple print and scan lookups or a direct film scan can share the final
map when no intervening owner needs retirement.

For the strided main pass, a short optical sequence of at most three
reflections can end at the film density fence. The bounded grain path
using just the two image planes can run with the print/scan lookup and
final map. The negative tap remains between grain and printing. If a
lookup is rejected, pending work drains before the full spectral path.
The camera, film density and DIR completion points are retained.
Physical reflections, large kernels and incompatible settings retain their
original boundaries. The shader order and scratch retirement points are
unchanged. Export retains its existing schedule.

## Interactive and refined transfers

For an eligible QUICK miss at up to 512 per side, the original f32 input,
film log, corrected density and output can share one GPU submission. The two
cache candidates occupy separate tails of the final staging buffer. A single
map returns all three planes. This requires both cache admissions and resolved
exposure. The active candidate allowance and the eliminated f64 input cover
the extra storage. Smaller leases and partial hits retain the split paths.
The two single-stage timers are zero for a combined submission. Use the
whole science duration. The 1536 grid still samples the original source.

The main refined pass validates a borrowed input once. Each checked tile
uploads only its expanded rectangle. Mapped output is validated through
the entire halo and only the core is copied into the private whole image.
Large transfers use the same two workers as preview hashing and RGBA
conversion. Each worker gets disjoint rows and joins before unmapping.
A resident camera field can share one finite-sample check across tiles
while its entire slice is immutably borrowed. Every tile still checks
the geometry, crop, sampling factor and strength. A different slice or
length requires its own finite check.

A discarded linear cache entry of exactly the right capacity can supply
this workspace. Its contents have no cache-hit status. Every core has to
complete before publication. For sRGB with unit exposure, the bitmap
writer can read this same allocation. After a successful unlock, the
allocation can move into the linear cache if the generation and lease
are still valid. Other color spaces and exposure changes retain the f64
conversion. The public linear API still returns an independent image.

## Timing

The `refinedPlan` stage counters are per-frame deltas of worker-local
submit-to-map wall times in microseconds. Each batch is attributed to the
stage that ends it. A joined optical pass is timed under FilmDensity,
and joined grain under Output. A zero for Halation or Grain can mean
that its work shared a batch. Timings include synchronization and driver time.
`readbackUs` covers host-side readback and cleanup. `keyUs` covers cache
admission and identity work. `prepassUs` measures field construction or reuse.
It overlaps the stage counters. On an explicit slider release the editor records
`previewReleaseToDrawMs` only for an observed matching refined draw.

The following additional wall times use microseconds.

- `planUs`, `allocateUs`, `tilesUs`, `finishUs` and `publishUs` cover grid
  planning, output workspace, main tile loop, final conversion and publication.
- Within `tilesUs`, `tileSetupUs` includes `tileUploadUs`. `tileWaitUs`
  covers submission through mapping. `tileReadbackUs` includes host copies,
  sample validation and resource retirement. A linear replay skips the tiles.
  Never sum these counters with the older whole-frame stage totals.
- `previewSourceAcquireMs` on Android counts source acquisition inside
  preparation, in milliseconds. `previewSourcePrefetched` flags the first
  matching consumer of a prefetched input. The render duration includes
  any wait on an in-flight read before acquiring the render mutex.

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
