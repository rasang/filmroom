#[cfg(feature = "resource-audit")]
#[path = "audited_resources.rs"]
mod audited_resources;
#[cfg(feature = "resource-audit")]
use audited_resources::{Buffer as AuditBuffer, BindGroup as AuditBindGroup, BindGroupEntry as AuditBindGroupEntry,
    BindGroupDescriptor as AuditBindGroupDescriptor, CommandEncoder as AuditCommandEncoder, CommandBuffer as AuditCommandBuffer};
#[cfg(not(feature = "resource-audit"))]
use wgpu::{Buffer as AuditBuffer, BindGroup as AuditBindGroup, BindGroupEntry as AuditBindGroupEntry,
    BindGroupDescriptor as AuditBindGroupDescriptor, CommandEncoder as AuditCommandEncoder, CommandBuffer as AuditCommandBuffer};
trait AuditDeviceExt {
    fn audit_create_bind_group(&self, desc: &AuditBindGroupDescriptor<'_>) -> AuditBindGroup;
    fn audit_create_command_encoder(&self, desc: &wgpu::CommandEncoderDescriptor<'_>) -> AuditCommandEncoder;
}
impl AuditDeviceExt for wgpu::Device {
    #[inline(always)]
    fn audit_create_bind_group(&self, desc: &AuditBindGroupDescriptor<'_>) -> AuditBindGroup {
        #[cfg(feature = "resource-audit")] { audited_resources::bind_group(self, desc) }
        #[cfg(not(feature = "resource-audit"))] { export_tiles::bind_group(self, desc) }
    }
    #[inline(always)]
    fn audit_create_command_encoder(&self, desc: &wgpu::CommandEncoderDescriptor<'_>) -> AuditCommandEncoder {
        #[cfg(feature = "resource-audit")] { audited_resources::encoder(self, desc) }
        #[cfg(not(feature = "resource-audit"))] { self.create_command_encoder(desc) }
    }
}

/// wgpu compute backend — dispatches WGSL shaders on GPU via Metal/Vulkan/DX12.


// RESOURCE_AUDIT_FORWARDERS_BEGIN
// Feature-off methods are inline, exact forwarding only: no observer, TLS,
// extra allocation, drop, submit, map, wait or planner change.
#[cfg(feature = "wgpu-backend")]
trait CensusDeviceExt {
    fn census_create_buffer(&self, desc: &wgpu::BufferDescriptor<'_>) -> AuditBuffer;
    fn census_create_buffer_init(&self, desc: &wgpu::util::BufferInitDescriptor<'_>) -> AuditBuffer;
}
#[cfg(feature = "wgpu-backend")]
impl CensusDeviceExt for wgpu::Device {
    #[inline(always)]
    fn census_create_buffer(&self, desc: &wgpu::BufferDescriptor<'_>) -> AuditBuffer {
        let buffer = self.create_buffer(desc);
        #[cfg(feature = "resource-audit")]
        crate::resource_audit::buffer_created(desc.label, buffer.size(), desc.usage.bits(),
            desc.usage.contains(wgpu::BufferUsages::STORAGE),
            desc.usage.contains(wgpu::BufferUsages::MAP_READ), 0);
        #[cfg(feature = "resource-audit")]
        { AuditBuffer::new(buffer, desc.mapped_at_creation && !desc.usage.contains(wgpu::BufferUsages::MAP_WRITE)) }
        #[cfg(not(feature = "resource-audit"))]
        { buffer }
    }
    #[inline(always)]
    fn census_create_buffer_init(&self, desc: &wgpu::util::BufferInitDescriptor<'_>) -> AuditBuffer {
        use wgpu::util::DeviceExt;
        // wgpu 24 stages non-MAP_WRITE mapped-at-creation initialization.
        // Mark before the API call so an unmap/submit panic cannot hide pending work.
        #[cfg(feature = "resource-audit")]
        if !desc.contents.is_empty() && !desc.usage.contains(wgpu::BufferUsages::MAP_WRITE) {
            crate::resource_audit::resident_owners::mark_pending_write();
        }
        #[cfg(not(feature = "resource-audit"))]
        if !desc.contents.is_empty() && !desc.usage.contains(wgpu::BufferUsages::MAP_WRITE) {
            THREAD_WRITES.with(|v| v.set(v.get().wrapping_add(1)));
        }
        let buffer = self.create_buffer_init(desc);
        #[cfg(feature = "resource-audit")]
        crate::resource_audit::buffer_created(desc.label, buffer.size(), desc.usage.bits(),
            desc.usage.contains(wgpu::BufferUsages::STORAGE),
            desc.usage.contains(wgpu::BufferUsages::MAP_READ), desc.contents.len() as u64);
        #[cfg(feature = "resource-audit")]
        {
            let buffer = AuditBuffer::new(buffer, false);
            if !desc.contents.is_empty() && !desc.usage.contains(wgpu::BufferUsages::MAP_WRITE) { buffer.queue_write(); }
            buffer
        }
        #[cfg(not(feature = "resource-audit"))]
        { buffer }
    }
}
#[cfg(feature = "wgpu-backend")]
trait CensusQueueExt {
    fn census_write_buffer(&self, buffer: &AuditBuffer, offset: u64, data: &[u8]);
    fn write_preview_tile(&self, buffer: &AuditBuffer, tile: crate::PreviewInput<'_>) -> Option<()>;
}
#[cfg(feature = "wgpu-backend")]
impl CensusQueueExt for wgpu::Queue {
    #[inline(always)]
    fn census_write_buffer(&self, buffer: &AuditBuffer, offset: u64, data: &[u8]) {
        #[cfg(feature = "resource-audit")]
        if !data.is_empty() { buffer.queue_write(); }
        #[cfg(not(feature = "resource-audit"))]
        THREAD_WRITES.with(|v| v.set(v.get().wrapping_add(1)));
        self.write_buffer(buffer, offset, data);
        #[cfg(feature = "resource-audit")]
        crate::resource_audit::queue_write(data.len() as u64);
    }

    fn write_preview_tile(&self, buffer: &AuditBuffer, tile: crate::PreviewInput<'_>) -> Option<()> {
        let bytes = tile.sample_count() as u64 * 4;
        let mut staging = self.write_buffer_with(buffer, 0, wgpu::BufferSize::new(bytes)?)?;
        #[cfg(feature = "resource-audit")]
        buffer.queue_write();
        #[cfg(not(feature = "resource-audit"))]
        THREAD_WRITES.with(|v| v.set(v.get().wrapping_add(1)));
        tile.write_upload(&mut staging);
        drop(staging);
        #[cfg(feature = "resource-audit")]
        crate::resource_audit::queue_write(bytes);
        Some(())
    }
}
// RESOURCE_AUDIT_FORWARDERS_END

// Per-pass scratch. An original-grid lease can retain completed slots between calls.
#[cfg(not(feature = "resource-audit"))]
#[path = "export_tiles.rs"]
mod export_tiles;
#[cfg(not(feature = "resource-audit"))]
use export_tiles::Slot as TileSlot;

#[path = "wgpu_front.rs"]
mod front;
#[path = "preview_tiles.rs"]
mod preview_tiles;
#[path = "physical_strips.rs"]
mod physical_strips;
#[cfg(not(feature = "resource-audit"))]
#[path = "gaussian_series.rs"]
mod gaussian_series;
pub use physical_strips::PhysicalBlurStrip;
pub use preview_tiles::{OriginalScratch, PreviewNegative, PreviewTileScope};

trait TileConstant {
    fn tile_constant(&self, desc: &wgpu::util::BufferInitDescriptor<'_>) -> AuditBuffer;
    fn tile_uniform(&self, queue: &wgpu::Queue, key: &'static str, data: &[u8]) -> AuditBuffer;
    fn original_constant(&self, original: bool, desc: &wgpu::util::BufferInitDescriptor<'_>) -> AuditBuffer;
}
impl TileConstant for wgpu::Device {
    fn tile_constant(&self, desc: &wgpu::util::BufferInitDescriptor<'_>) -> AuditBuffer {
        #[cfg(not(feature = "resource-audit"))]
        if let Some(b) = export_tiles::constant(self, desc) {
            return b;
        }
        self.census_create_buffer_init(desc)
    }

    fn tile_uniform(&self, _queue: &wgpu::Queue, key: &'static str, data: &[u8]) -> AuditBuffer {
        #[cfg(not(feature = "resource-audit"))]
        if let Some(buf) = export_tiles::varying_uniform(self, _queue, key, data) {
            return buf;
        }
        self.tile_constant(&wgpu::util::BufferInitDescriptor {
            label: Some(key), contents: data, usage: wgpu::BufferUsages::UNIFORM,
        })
    }

    fn original_constant(&self, _original: bool, desc: &wgpu::util::BufferInitDescriptor<'_>) -> AuditBuffer {
        self.tile_constant(desc)
    }
}

#[cfg(feature = "wgpu-backend")]
use std::borrow::Cow;

#[cfg(feature = "wgpu-backend")]
use spektrafilm_math::image::ImageBuf;

#[cfg(feature = "wgpu-backend")]
use crate::{ComputeBackend, Lut3D};

#[cfg(feature = "wgpu-backend")]
thread_local! {
    // Incremented only by actual staging writes, including non-MAP_WRITE
    // mapped-at-creation initialization. A cancellation after an empty
    // stage must not strand those writes, nor fabricate an extra submit.
    #[cfg(not(feature = "resource-audit"))]
    static THREAD_WRITES: std::cell::Cell<u64> = const { std::cell::Cell::new(0) };
    static THREAD_SUBMITS: std::cell::Cell<u64> = const { std::cell::Cell::new(0) };
    // Differential tests only. Exercise identical resources, coordinates
    // and submit budgets with the old dispatch boundaries on this thread.
    #[cfg(test)]
    static SEPARATE_LOOKUPS: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
    #[cfg(test)]
    static LOOKUP_FUSIONS: std::cell::Cell<u32> = const { std::cell::Cell::new(0) };
    static THREAD_TILE_MS: std::cell::Cell<[f64;3]> = const { std::cell::Cell::new([0.;3]) };
    static THREAD_TRANSFER_MS: std::cell::Cell<[f64;3]> = const { std::cell::Cell::new([0.0;3]) };
    static THREAD_PREVIEW_COUNTS: std::cell::Cell<[u64;8]> = const { std::cell::Cell::new([0;8]) };
    static THREAD_PREVIEW_LONGEST: std::cell::Cell<f64> = const { std::cell::Cell::new(0.) };
    static THREAD_PREVIEW_MS: std::cell::Cell<[f64;8]> = const { std::cell::Cell::new([0.0;8]) };
    static THREAD_BATCH_MS: std::cell::Cell<[f64;5]> = const { std::cell::Cell::new([0.0;5]) };
    static THREAD_RESIDENT_PROGRESS: std::cell::Cell<Option<ResidentBatchProgress>> = const { std::cell::Cell::new(None) };
    static THREAD_BLUR_CONTEXT: std::cell::Cell<Option<BlurWaitContext>> = const { std::cell::Cell::new(None) };
    static THREAD_WAIT_SNAPSHOT: std::cell::Cell<Option<MapWaitSnapshot>> = const { std::cell::Cell::new(None) };
    static THREAD_RESIDENT_FAILURE: std::cell::Cell<Option<ResidentBatchFailure>> = const { std::cell::Cell::new(None) };
}

#[cfg(feature = "wgpu-backend")]
#[path = "startup.rs"]
mod startup;
pub use startup::{InitFailure, buffer_compute_limits};

fn poll_init<F: std::future::Future>(future: F) -> Option<F::Output> {
    struct Wake;
    impl std::task::Wake for Wake { fn wake(self: std::sync::Arc<Self>) {} }
    let waker = std::task::Waker::from(std::sync::Arc::new(Wake));
    let mut cx = std::task::Context::from_waker(&waker);
    let mut future = std::pin::pin!(future);
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(6);
    loop {
        match future.as_mut().poll(&mut cx) {
            std::task::Poll::Ready(value) => return Some(value),
            std::task::Poll::Pending if std::time::Instant::now() < deadline =>
                std::thread::sleep(std::time::Duration::from_millis(2)),
            std::task::Poll::Pending => return None,
        }
    }
}

/// Borrow a `&[Scalar]` as `&[f32]` for GPU upload.
/// Zero-copy in f32 mode; allocates a converted Vec in f64 mode.
#[cfg(all(feature = "wgpu-backend", not(feature = "precision-f64")))]
#[inline]
fn scalars_to_f32(v: &[spektrafilm_math::precision::Scalar]) -> std::borrow::Cow<'_, [f32]> {
    std::borrow::Cow::Borrowed(v)
}

/// Fixed, non-driver stage identifiers suitable for progress/diagnostics.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResidentStage { Front, CameraOptics, Halation, FilmLog, FilmDensity, Dir, Grain, Print, Scan, Glare, Output }
impl ResidentStage {
    pub fn as_str(self) -> &'static str {
        match self { Self::Front=>"front", Self::CameraOptics=>"camera_optics", Self::Halation=>"halation",
            Self::FilmLog=>"film_log", Self::FilmDensity=>"film_density", Self::Dir=>"dir", Self::Grain=>"grain", Self::Print=>"print",
            Self::Scan=>"scan", Self::Glare=>"glare", Self::Output=>"output" }
    }
}
/// Only proven-complete submissions contribute to this per-thread snapshot.
#[derive(Debug, Clone, Copy)]
pub struct ResidentBatchProgress {
    pub stage: ResidentStage,
    pub completed_batches: u32,
    pub batch_elapsed_ms: f64,
    pub chain_gpu_wait_ms: f64,
}
#[derive(Debug, Clone, Copy)]
pub struct ResidentBatchFailure { pub stage: ResidentStage, pub elapsed_ms: f64, pub detail: failure_trace::Snapshot, pub wait: Option<MapWaitSnapshot> }
/// Captured before panic hooks/unwinding, not GPU execution duration.
#[derive(Debug, Clone, Copy, Default)]
pub struct BlurWaitContext { pub component: u32, pub channel: u32, pub radius: u32, pub width: u32, pub height: u32, pub horizontal: Option<bool> }
#[derive(Debug, Clone, Copy, Default)]
pub struct MapWaitSnapshot {
    pub blur: Option<BlurWaitContext>,
    pub elapsed_ms: f64,
    pub poll_count: u64,
    pub max_poll_ms: f64,
    pub max_sleep_ms: f64,
    pub completed_maps: usize,
    pub expected_maps: usize,
}
#[path = "failure_trace.rs"]
pub mod failure_trace;
#[path = "tile_metrics.rs"]
pub mod tile_metrics;
#[cfg(feature = "wgpu-backend")]
struct ResidentBatchAttempt { stage: ResidentStage, start: std::time::Instant, completed: bool }
#[cfg(all(feature = "wgpu-backend", not(feature = "resource-audit")))]
impl ResidentBatchAttempt {
    // A move closure assigning only to the Copy flag captures a copy of that
    // field. Consuming self keeps the Drop guard alive through the map callback.
    fn finish(mut self) {
        self.completed = true;
    }
}
#[cfg(feature = "wgpu-backend")]
impl Drop for ResidentBatchAttempt {
    fn drop(&mut self) {
        if !self.completed {
            THREAD_RESIDENT_FAILURE.with(|v| v.set(Some(ResidentBatchFailure {
                stage: self.stage, detail: failure_trace::snapshot(), wait: THREAD_WAIT_SNAPSHOT.with(std::cell::Cell::get), elapsed_ms: self.start.elapsed().as_secs_f64() * 1000.0 })));
        }
    }
}

/// Return failure telemetry owned by this export attempt, even if the first
/// submit unwinds before its success counter advances. Consuming the snapshot
/// prevents a later CPU-only or rejected-adapter attempt from inheriting it.
/// This does not acknowledge any submission or change device quarantine.
#[cfg(feature = "wgpu-backend")]
pub fn observe_resident_attempt<T>(attempt: impl FnOnce() -> T)
    -> (std::thread::Result<T>, Option<ResidentBatchFailure>)
{
    THREAD_RESIDENT_FAILURE.with(|v| v.set(None));
    THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
    THREAD_BLUR_CONTEXT.with(|v| v.set(None));
    failure_trace::reset();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(attempt));
    let failure = THREAD_RESIDENT_FAILURE.with(|v| v.replace(None));
    (result, failure)
}

/// Must match the 1D point-kernel WGSL declarations. Spatial kernels stay
/// 16x16 and reduction kernels keep their own values-per-group contract.
pub const POINT_WORKGROUP_SIZE: u32 = 256;
/// Eight interleaved scalar loads per lane in preview_front_max.wgsl.
const FRONT_MAXIMUM_SAMPLES: u32 = 8 * POINT_WORKGROUP_SIZE;

/// Checked 1D dispatch geometry, including shader u32 addressing. Separate
/// from buffer admission; callers must satisfy both limits.
pub fn point_dispatch_groups(values: u64, max_groups: u32) -> Option<u32> {
    if values == 0 || values > u64::from(u32::MAX) { return None; }
    let groups=values.div_ceil(u64::from(POINT_WORKGROUP_SIZE));
    (groups <= u64::from(max_groups)).then_some(groups as u32)
}

#[cfg(feature = "wgpu-backend")]
fn supports_resident_workgroups(limits: &wgpu::Limits) -> bool {
    limits.max_compute_invocations_per_workgroup >= POINT_WORKGROUP_SIZE
        && limits.max_compute_workgroup_size_x >= POINT_WORKGROUP_SIZE
        && limits.max_compute_workgroup_size_y >= 16
        && limits.max_compute_workgroup_size_z >= 1
}

/// FIR Gaussian-blur half-width `ceil(3σ)`, hard-capped so a pathological σ
/// can never build a multi-thousand-tap kernel that hangs the GPU (a
/// monster kernel froze the display once). Callers that need a blur wider
/// than this must downsample first (the diffusion filter does). 256 → at
/// most a 513-tap separable kernel; well above any legitimate σ here
/// (halation tops out at tens of pixels).
const MAX_BLUR_RADIUS: u32 = 256;

#[inline]
fn fir_blur_radius(sigma: f32) -> u32 {
    ((3.0_f32 * sigma).ceil() as u32).min(MAX_BLUR_RADIUS)
}

// The horizontal shader starts at max(core.y - radius, 0). Cover the
// vertical dispatch's partial last workgroup too, never sampling stale rows
// when the next Gaussian reuses the same intermediate with a different radius.
fn gaussian_core_groups([_, y, w, h]: [u32; 4], rows: u32, radius: u32) -> [u32; 3] {
    let vertical = h.div_ceil(16);
    let bottom = y.saturating_add(vertical * 16).saturating_add(radius).min(rows);
    [w.div_ceil(16), (bottom - y.saturating_sub(radius)).div_ceil(16), vertical]
}

/// A large original can have a very wide third bounce yet two cheap scatter
/// kernels. Join those two, plus the first bounce only when the three actual
/// FIRs fit the existing preview limit of 3 × 49 taps per axis. Every later
/// bounce keeps its own cancellation point. Never apply this to physical PSF.
fn original_scatter_group(h: &crate::HalationGpuParams) -> u32 {
    if h.back_reflection.is_some() || !h.scatter_amount.is_finite() || h.scatter_amount <= 0.
        || !(0.0..=8.0).contains(&h.scatter_core_px)
        || !(0.0..=8.0).contains(&h.scatter_tail_px) { return 1; }
    let taps = |sigma: f32| 2 * fir_blur_radius(sigma.max(0.01)) + 1;
    if h.halation_amount > 0. && h.halation_n_bounces > 0
        && (0.0..=24.0).contains(&h.halation_first_sigma_px)
        && taps(h.scatter_core_px) + taps(h.scatter_tail_px)
            + taps(h.halation_first_sigma_px) <= 3 * 49 { 3 } else { 2 }
}

/// A reduced original-region stack may end at the existing density fence.
/// Bound the actual FIR and resampling traffic below the previous short
/// optical stack (117 taps per axis at 1 MP). Leave 42 Mi samples of
/// headroom for the pointwise finish and costs beyond RGB loads/stores.
fn bounded_original_optics(
    full_groups: (u32, u32), jobs: impl Iterator<Item = (u64, Option<[u32; 2]>)>,
) -> bool {
    const LIMIT: u64 = 192 * 1024 * 1024;
    let pixels = |(x, y): (u32, u32)| u64::from(x) * u64::from(y) * 16 * 16;
    let full = pixels(full_groups);
    // Scatter mix, final add, renormalization. Include the rounded-up
    // workgroups even at image edges and on very narrow tiles.
    let mut cost = full * 10;
    let mut reduced = false;
    for (taps, grid) in jobs {
        let work = match grid {
            Some([w, h]) => {
                reduced = true;
                let small = pixels((w.div_ceil(16), h.div_ceil(16)));
                // Always charge a complete 8x8 tent plus store, even if
                // reused. Four bilinear reads, accumulation or copy-out.
                cost += small * 65 + full * 8;
                small
            }
            None => {
                cost += full * 3; // Separate bounce accumulation.
                full
            }
        };
        cost += work * 2 * (taps + 1); // H and V, including each store.
        if cost > LIMIT { return false; }
    }
    reduced
}

/// Samples loaded/stored by the four-output FIR kernel. The shader reads
/// taps + 3 RGB values per group of four adjacent outputs, including on
/// partial workgroups. Guard the pointwise front and both scatter stages,
/// and account for reduction, interpolation and reconstruction.
fn optical_join_work(
    [w, h]: [u32; 2], hp: &crate::HalationGpuParams, multiscale: bool, scatter_only: bool,
) -> Option<u64> {
    if hp.back_reflection.is_some() || hp.halation_n_bounces > 3 || w == 0 || h == 0 { return None; }
    // Each FIR group owns two adjacent 16-pixel columns, including
    // the unused half of a partially covered group on odd widths.
    let area = |a: u32, b: u32| u64::from(a.div_ceil(32)) * u64::from(b.div_ceil(16)) * 512;
    let full = area(w,h);
    if full > 2 * 1024 * 1024 { return None; }
    // Pointwise front, scatter mix, final log/packing, optional camera mix.
    let mut work = full * if multiscale || scatter_only { 19 } else { 14 };
    let scatter = [hp.scatter_core_px, hp.scatter_tail_px].into_iter().filter(|_| hp.scatter_amount > 0.);
    let bounces = (0..hp.halation_n_bounces).filter(|_| !scatter_only && hp.halation_amount > 0.)
        .map(|k| hp.halation_first_sigma_px * ((k as f32) + 1.).sqrt());
    // The coalesced camera ends no later than the third blur in fast_prefix.
    let max = if multiscale { 3 } else { 5 };
    for sigma in scatter.chain(bounces).take(max) {
        if !sigma.is_finite() || sigma < 0. { return None; }
        let radius = fir_blur_radius(sigma.max(0.01));
        let (factor, radius, _) = if multiscale && w >= 5 && h >= 5 {
            export_gaussian(sigma, radius)
        } else { (1, radius, sigma) };
        let grid = if factor == 1 {
            work += full * 3; // bounce/accumulation
            full
        } else {
            // Worst-case phase + two guard cells at every level.
            let small = area((w+factor-1).div_ceil(factor)+2, (h+factor-1).div_ceil(factor)+2);
            work += small * u64::from(4 * factor * factor + 1) + full * 8;
            small
        };
        let taps = 2 * u64::from(radius) + 1;
        work += grid * (taps + 3) / 2 + grid * 2;
    }
    Some(work)
}

/// Choose intermediate fences for high-resolution, full-grid Gaussian
/// jobs only. A set bit after job i means submit before the next blur.
/// The last group always ends at the existing density fence, where the
/// optical owners retire. The 192 Mi-sample cap is the original-region
/// bound. Charge both axes, stores, bounce additions, mix and renormalize
/// including rounded-up workgroups, even when the edges are clipped.
fn hd_optical_fences(groups: (u32, u32), jobs: impl Iterator<Item=u64>, target: u64) -> Option<u8> {
    const LIMIT: u64 = 192 * 1024 * 1024;
    let pixels = u64::from(groups.0).checked_mul(u64::from(groups.1))?.checked_mul(256)?;
    if pixels == 0 || pixels > LIMIT / 10 { return None; }
    let overhead = pixels * 10;
    let mut cost = overhead;
    let mut fences = 0;
    let mut count = 0;
    for taps in jobs {
        if count == 5 || !(1..=63).contains(&taps) { return None; }
        let job = pixels * (2*(taps + 1) + 3);
        if job + overhead > LIMIT { return None; }
        // A single valid FIR stays intact, even above the soft target.
        if count > 0 && cost + job > target.min(LIMIT) {
            fences |= 1 << (count - 1);
            cost = overhead;
        }
        cost += job;
        count += 1;
    }
    (count > 0).then_some(fences)
}

// Shared with the original-image support calculation. These are the actual
// unnormalized exponential DIR weights and Gaussian width multipliers.
const TAIL_FIT: [(f32, f32); 3] =
    [(0.1633, 0.5360), (0.6496, 1.5236), (0.1870, 2.7684)];

// Each 128-lane workgroup covers two adjacent 16×16 logical tiles. Both
// axes have the same 32×16 footprint: the vertical pass never consumes a
// column not produced by the horizontal pass. Keep four ordered sums per
// lane. The final half group is clipped by the unchanged image bounds.
const ORIGINAL_FIR_H: &str = concat!(
    "const ACCUMULATE = false; const HORIZONTAL = true; const WG_X = 8u; const WG_Y = 16u;\n",
    include_str!("../../spektrafilm-shaders/wgsl/original_fir.wgsl.inc"));
const ORIGINAL_FIR_V: &str = concat!(
    "const ACCUMULATE = false; const HORIZONTAL = false; const WG_X = 32u; const WG_Y = 4u;\n",
    include_str!("../../spektrafilm-shaders/wgsl/original_fir.wgsl.inc"));

const ORIGINAL_FIR_ACCUMULATE: &str = concat!(
    "const ACCUMULATE = true; const HORIZONTAL = false; const WG_X = 32u; const WG_Y = 4u;\n",
    include_str!("../../spektrafilm-shaders/wgsl/original_fir.wgsl.inc"));

/// Keep the original stride and clamping edges. Only the number and origin
/// of independent output invocations change. Scatter still writes all of C/D
/// before the pointwise accumulator consumes either plane.
#[derive(Clone, Copy)]
struct OriginalBounceGrid {
    origin_xy: u32,
    horizontal: [(u32, u32); 4],
    vertical: (u32, u32),
}

impl OriginalBounceGrid {
    /// Full-resolution reflection output used by DIR and the retained finish.
    /// Both full-resolution FIRs and export-grid expansion use this bound.
    fn window(p: &crate::FilmChainParams<'_>, finish: FinishRegion) -> Option<[u32; 4]> {
        // DIR uses direct FIR or box reduction, a bounded FIR and bilinear
        // expansion. For 2×/4× boxes the outer bilinear neighbour's far
        // sample is at most d + d/2 - 1 pixels away for any phase. Count
        // this once in addition to the actual reduced kernel support.
        // Keep even zero-weight tail jobs.
        let pad = if let Some(d) = &p.dir_couplers {
            if !d.diffusion_size_px.is_finite() || !d.diffusion_tail_px.is_finite() {
                return None;
            }
            let support = |sigma: f32| {
                let sigma = sigma.max(0.01);
                let factor = if p.multiscale_origin.is_some() {
                    crate::optical_blur_factor(sigma)
                } else {
                    1
                };
                let (radius, margin) = dir_fir_support(sigma, factor);
                radius * factor + margin
            };
            TAIL_FIT.iter().fold(support(d.diffusion_size_px), |n, &(_, ratio)|
                n.max(support(ratio * d.diffusion_tail_px)))
        } else { 0 };
        let [x, y, w, h] = finish.window;
        let (left, top) = (x.saturating_sub(pad), y.saturating_sub(pad));
        let width = (x + w + pad).min(p.image.width()) - left;
        let height = (y + h + pad).min(p.image.height()) - top;
        Some([left, top, width, height])
    }

    fn plan(p: &crate::FilmChainParams<'_>, finish: FinishRegion) -> Option<Self> {
        let hp = p.halation.as_ref()?;
        let size = [p.image.width(), p.image.height()];
        if hp.export_optics || hp.back_reflection.is_some() || hp.scatter_amount <= 0.
            || hp.halation_amount <= 0. || !hp.scatter_amount.is_finite()
            || !hp.halation_amount.is_finite() || !hp.halation_first_sigma_px.is_finite()
            || !(1..=4).contains(&hp.halation_n_bounces)
            || size.iter().any(|&axis| axis > u16::MAX as u32) { return None; }
        // Each horizontal pass only supplies the rows its own vertical
        // pass reads, including the last rounded-up workgroup.
        let window = Self::window(p, finish)?;
        let (origin_xy, _, vertical) = dir_blur_grid(window, size, [0, 0], 1, 0);
        let mut horizontal = [(0, 0); 4];
        for (k, groups) in horizontal.iter_mut().take(hp.halation_n_bounces as usize).enumerate() {
            let sigma = hp.halation_first_sigma_px * (k as f32 + 1.).sqrt();
            *groups = dir_blur_grid(window, size, [0, 0], 1, fir_blur_radius(sigma.max(0.01))).1;
        }
        Some(Self { origin_xy, horizontal, vertical })
    }
}

/// The final halation expansion already excludes pixels that cannot
/// contribute to DIR or the retained grain window. Log, film sensitometry
/// and DIR matmul are each pointwise, without a global index or neighbour
/// access. Bind the same enclosing linear span in every RGB plane for those
/// three kernels only. All subsequent FIRs still see the original strides.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct OriginalPointSpan {
    first: u32,
    count: u32,
}

impl OriginalPointSpan {
    fn plan(size: [u32; 2], window: [u32; 4], alignment: u32) -> Option<Self> {
        let [width, height] = size;
        let [x, y, w, h] = window;
        if !alignment.is_power_of_two() || w == 0 || h == 0
            || x.checked_add(w)? > width || y.checked_add(h)? > height { return None; }
        let total = width.checked_mul(height)?;
        // For a power-of-two byte alignment, an RGB f32 pixel (12 bytes)
        // contributes two factors of two. Round out, including on odd widths.
        let step = (alignment / 4).max(1);
        let first = (y * width + x) / step * step;
        let end = (y + h - 1) * width + x + w;
        let count = end - first;
        (count.div_ceil(POINT_WORKGROUP_SIZE) < total.div_ceil(POINT_WORKGROUP_SIZE))
            .then_some(Self { first, count })
    }

    fn entry(self, binding: u32, buffer: &AuditBuffer) -> AuditBindGroupEntry<'_> {
        #[cfg(not(feature = "resource-audit"))]
        if self.first != 0 {
            return AuditBindGroupEntry {
                binding,
                resource: wgpu::BindingResource::Buffer(wgpu::BufferBinding {
                    buffer, offset: u64::from(self.first) * 12,
                    size: wgpu::BufferSize::new(u64::from(self.count) * 12),
                }),
            };
        }
        AuditBindGroupEntry { binding, resource: buffer.as_entire_binding() }
    }
}

/// Only the finish window and density taps need corrected DIR output.
/// The remaining local blur is the grain FIR. Keep its complete support and
/// the same two-pixel rounding margin as the tile planner.
#[derive(Clone, Copy, Debug)]
enum ExportReadback { Log([u32;4]), Boxes(u32), ScatterBoxes([u32;4]) }

enum ChainReadback {
    #[cfg(not(feature = "resource-audit"))]
    Pending,
    Owned(crate::ExportRgb),
    PreviewWritten { supports_original_patch: bool },
}
#[derive(Clone, Copy, Debug)]
struct FinishRegion {
    window: [u32; 4],
    core: [u32; 4],
}

impl FinishRegion {
    fn plan(p: &crate::FilmChainParams<'_>, core: [u32; 4]) -> Option<Self> {
        if (!p.defer_gamut_to_cpu && p.start_at != crate::ChainStart::FilmLog)
            || !p.image.is_f32()
            || !matches!(p.start_at, crate::ChainStart::Rgb | crate::ChainStart::FilmLog)
        {
            return None;
        }
        Self::for_core(p, core)
    }

    // Original and high-resolution preview tiles keep their own RGB-to-DIR
    // prefix, coordinates, optics and gamut. Only scratch-only tiles can
    // pack a finish. Capturing or replaying a negative needs its full halo.
    fn for_preview(p: &crate::FilmChainParams<'_>, out: &crate::PreviewOutput<'_>,
        tile: &preview_tiles::Tile) -> Option<Self> {
        let core = out.finish_core()?;
        if cfg!(feature = "resource-audit") || !tile.scratch_only()
            || (p.defer_gamut_to_cpu && !out.input().needs_export_finish())
            || !matches!(p.start_at, crate::ChainStart::Rgb | crate::ChainStart::FilmLog) || p.multiscale_origin.is_none()
            || !matches!(p.image, crate::ChainImage::Preview(_)) { return None; }
        Self::for_core(p, core)
    }

    fn for_core(p: &crate::FilmChainParams<'_>, core: [u32; 4]) -> Option<Self> {
        if !p.stage_batched || p.stop_after != crate::ChainStop::Full || p.neutral_media.is_some()
            || p.enlarger_diffusion.is_some() || p.enlarger_scattered.is_some()
            || p.glare.is_some() || p.scanner_lens_blur_px.is_some() || p.unsharp.is_some()
        {
            return None;
        }
        let pad = match p.grain.as_ref() {
            Some(g) if g.microstructure.is_some() || !g.grain_blur.is_finite() => return None,
            Some(g) if g.grain_blur > 0.0 => fir_blur_radius(g.grain_blur.max(0.01)) + 2,
            _ => 0,
        };
        let [x, y, w, h] = core;
        let (width, height) = (p.image.width(), p.image.height());
        let (right, bottom) = (x.checked_add(w)?, y.checked_add(h)?);
        if w == 0 || h == 0 || right > width || bottom > height {
            return None;
        }
        let (ox, oy) = (x.saturating_sub(pad), y.saturating_sub(pad));
        let cw = right.saturating_add(pad).min(width) - ox;
        let ch = bottom.saturating_add(pad).min(height) - oy;
        // Skip the gather and ping-pong copy for modest overlaps.
        let expanded = u64::from(width) * u64::from(height);
        let packed = u64::from(cw) * u64::from(ch);
        if expanded - packed < expanded.div_ceil(4) {
            return None;
        }
        Some(Self { window: [ox, oy, cw, ch], core: [x - ox, y - oy, w, h] })
    }

    fn trim(self, rgb: &mut Vec<f32>) -> (u32, u32) {
        let [x, y, w, h] = self.core;
        let stride = self.window[2] as usize * 3;
        let row_len = w as usize * 3;
        for row in 0..h as usize {
            let from = (row + y as usize) * stride + x as usize * 3;
            rgb.copy_within(from..from + row_len, row * row_len);
        }
        rgb.truncate(h as usize * row_len);
        (w, h)
    }
}

// Regions need both coordinates. Avoid per-pixel integer division on
// normal tiles, preserving a linear fallback for extreme aspect ratios.
fn region_dispatch(w: u32, h: u32, limit: u32, linear: &'static str) -> (&'static str, [u32; 2]) {
    if w.max(h).div_ceil(16) <= limit {
        ("region_grid", [w.div_ceil(16), h.div_ceil(16)])
    } else {
        (linear, [w.checked_mul(h).expect("validated region").div_ceil(POINT_WORKGROUP_SIZE), 1])
    }
}

fn encode_region(encoder: &mut AuditCommandEncoder, job: &CachedPipelineRef,
    group: &AuditBindGroup, groups: [u32; 2]) {
    let mut pass = encoder.begin_compute_pass(&Default::default());
    pass.set_pipeline(&job.pipeline);
    pass.set_bind_group(0, group, &[]);
    pass.dispatch_workgroups(groups[0], groups[1], 1);
}

// A word copy preserves the corrected-density bits, including signed zero.
// Parameters: first pixel, source stride, destination stride, pixel count.
const PACK_DENSITY: &str = r#"
    @group(0) @binding(0) var<uniform> par: vec4<u32>;
    @group(0) @binding(1) var<storage, read> src: array<u32>;
    @group(0) @binding(2) var<storage, read_write> dst: array<u32>;
    @compute @workgroup_size(256)
    fn main(@builtin(global_invocation_id) id: vec3<u32>) {
        let i = id.x;
        if i >= par.w || par.z == 0u { return; }
        region_pixel(i, par.x + (i / par.z) * par.y + i % par.z);
    }
    @compute @workgroup_size(16, 16)
    fn region_grid(@builtin(global_invocation_id) gid: vec3<u32>) {
        let i = gid.y * par.z + gid.x;
        if gid.x >= par.z || i >= par.w { return; }
        region_pixel(i, par.x + gid.y * par.y + gid.x);
    }
    fn region_pixel(i: u32, j: u32) {
        if i >= arrayLength(&dst) / 3u || j >= arrayLength(&src) / 3u { return; }
        dst[i * 3u] = src[j * 3u];
        dst[i * 3u + 1u] = src[j * 3u + 1u];
        dst[i * 3u + 2u] = src[j * 3u + 2u];
    }
"#;

#[cfg(all(feature = "wgpu-backend", feature = "precision-f64"))]
#[inline]
fn scalars_to_f32(v: &[spektrafilm_math::precision::Scalar]) -> std::borrow::Cow<'static, [f32]> {
    std::borrow::Cow::Owned(v.iter().map(|&s| s as f32).collect())
}

/// Convert a `Vec<f32>` from GPU readback into `Vec<Scalar>`.
/// Zero-copy (identity) in f32 mode; allocates in f64 mode.
#[cfg(all(feature = "wgpu-backend", not(feature = "precision-f64")))]
#[inline]
fn f32_to_scalars(v: Vec<f32>) -> Vec<spektrafilm_math::precision::Scalar> {
    // RESOURCE_AUDIT_BEGIN
    #[cfg(feature = "resource-audit")]
    {
        crate::resource_audit::observe_host("readback_f32_identity",
            crate::resource_audit::HostObservationKind::VecCapacity, v.capacity() as u64 * 4);
    }
    // RESOURCE_AUDIT_END
    v
}

/// Sanitize NaN values in spectral inputs before GPU upload.
///
/// **Why this exists**: profile JSON has NaN values for `channel_density` /
/// `base_density` at UV/IR wavelengths where the dye/base density isn't
/// measured. Python's `density_to_light` zeros NaN values out (correctly
/// excluding those wavelengths from the einsum). WGSL on Metal compiles with
/// fast-math semantics and optimizes away `x != x` NaN checks, so we cannot
/// rely on in-shader NaN handling. We sanitize CPU-side instead:
///
/// - `channel_density` NaN → 0
/// - `base_density` NaN OR any of its row in channel_density is NaN → +1000
///   (so `pow(10, -1000) ≈ 0` zeros the whole wavelength's contribution)
///
/// This preserves Python's wavelength-skipping semantics exactly.
#[cfg(feature = "wgpu-backend")]
fn sanitize_spectral_inputs(
    channel_density: &[[f64; 3]],
    base_density: &[f64],
    n_wl: usize,
) -> (Vec<f32>, Vec<f32>) {
    let mut cd = Vec::with_capacity(n_wl * 3);
    let mut bd = Vec::with_capacity(n_wl);
    for wl in 0..n_wl {
        let r = channel_density[wl][0];
        let g = channel_density[wl][1];
        let b = channel_density[wl][2];
        let base = if wl < base_density.len() {
            base_density[wl]
        } else {
            f64::NAN
        };
        let row_has_nan = r.is_nan() || g.is_nan() || b.is_nan() || base.is_nan();
        cd.push(if r.is_nan() { 0.0 } else { r as f32 });
        cd.push(if g.is_nan() { 0.0 } else { g as f32 });
        cd.push(if b.is_nan() { 0.0 } else { b as f32 });
        bd.push(if row_has_nan { 1000.0 } else { base as f32 });
    }
    (cd, bd)
}

#[cfg(feature = "wgpu-backend")]
enum SmallF32Buf<const N: usize> {
    Stack([f32; N], usize),
    Heap(Vec<f32>),
}

#[cfg(feature = "wgpu-backend")]
impl<const N: usize> SmallF32Buf<N> {
    // Preserve full nonstandard profiles instead of truncating to CMF_X.
    fn from_values(len: usize, values: impl Iterator<Item = f32>) -> Self {
        if len > N { return Self::Heap(values.collect()); }
        let mut out = [0.0; N];
        for (dst, src) in out.iter_mut().zip(values) { *dst = src; }
        Self::Stack(out, len)
    }

    fn as_slice(&self) -> &[f32] {
        match self {
            Self::Stack(arr, len) => &arr[..*len],
            Self::Heap(v) => v.as_slice(),
        }
    }
}

#[cfg(feature = "wgpu-backend")]
fn sanitize_spectral_inputs_stack(
    channel_density: &[[f64; 3]],
    base_density: &[f64],
    n_wl: usize,
) -> (
    SmallF32Buf<{ spektrafilm_math::spectral::CMF_X.len() * 3 }>,
    SmallF32Buf<{ spektrafilm_math::spectral::CMF_X.len() }>,
) {
    const MAX_WL: usize = spektrafilm_math::spectral::CMF_X.len();
    if n_wl <= MAX_WL {
        let mut cd = [0.0f32; MAX_WL * 3];
        let mut bd = [0.0f32; MAX_WL];
        for wl in 0..n_wl {
            let r = channel_density[wl][0];
            let g = channel_density[wl][1];
            let b = channel_density[wl][2];
            let base = if wl < base_density.len() { base_density[wl] } else { f64::NAN };
            let row_has_nan = r.is_nan() || g.is_nan() || b.is_nan() || base.is_nan();
            cd[wl * 3] = if r.is_nan() { 0.0 } else { r as f32 };
            cd[wl * 3 + 1] = if g.is_nan() { 0.0 } else { g as f32 };
            cd[wl * 3 + 2] = if b.is_nan() { 0.0 } else { b as f32 };
            bd[wl] = if row_has_nan { 1000.0 } else { base as f32 };
        }
        (SmallF32Buf::Stack(cd, n_wl * 3), SmallF32Buf::Stack(bd, n_wl))
    } else {
        let (cd, mut bd) = sanitize_spectral_inputs(channel_density, base_density, n_wl);
        bd.resize(n_wl, 0.0);
        (SmallF32Buf::Heap(cd), SmallF32Buf::Heap(bd))
    }
}

#[cfg(all(feature = "wgpu-backend", feature = "precision-f64"))]
#[inline]
fn f32_to_scalars(v: Vec<f32>) -> Vec<spektrafilm_math::precision::Scalar> {
    // RESOURCE_AUDIT_BEGIN
    #[cfg(feature = "resource-audit")]
    {
        use crate::resource_audit::{observe_host, HostObservationKind};
        let input_capacity = v.capacity() as u64 * 4;
        observe_host("readback_f32", HostObservationKind::VecCapacity, input_capacity);
        let output: Vec<spektrafilm_math::precision::Scalar> = v.into_iter().map(|x| x as f64).collect();
        let output_capacity = output.capacity() as u64 * 8;
        observe_host("converted_f64", HostObservationKind::VecCapacity, output_capacity);
        observe_host("f32_to_f64", HostObservationKind::ConversionCapacityEnvelope,
            input_capacity.saturating_add(output_capacity));
        output
    }
    #[cfg(not(feature = "resource-audit"))]
    // RESOURCE_AUDIT_END
    v.into_iter().map(|x| x as f64).collect()
}

#[cfg(feature = "wgpu-backend")]
static PIPELINE_CACHE_DIR: std::sync::OnceLock<std::path::PathBuf> = std::sync::OnceLock::new();

/// Configure a writable directory for persistent Vulkan pipeline caches before
/// the first `WgpuBackend` is constructed. Safe to call multiple times (first wins).
#[cfg(feature = "wgpu-backend")]
pub fn set_pipeline_cache_dir(dir: std::path::PathBuf) {
    let _ = PIPELINE_CACHE_DIR.set(dir);
}

#[cfg(feature = "wgpu-backend")]
fn pipeline_cache_file(info: &wgpu::AdapterInfo) -> Option<std::path::PathBuf> {
    let dir = PIPELINE_CACHE_DIR.get()?;
    let mut hash: u64 = 0xcbf29ce484222325;
    let mut mix = |bytes: &[u8]| {
        for &b in bytes {
            hash ^= u64::from(b);
            hash = hash.wrapping_mul(0x100000001b3);
        }
        hash ^= 0xff;
        hash = hash.wrapping_mul(0x100000001b3);
    };
    mix(b"spektrafilm-vk-cache-v1");
    mix(&info.vendor.to_le_bytes());
    mix(&info.device.to_le_bytes());
    mix(info.name.as_bytes());
    mix(info.driver.as_bytes());
    mix(info.driver_info.as_bytes());
    Some(dir.join(format!("vk-pipeline-cache-{hash:016x}.bin")))
}

#[cfg(feature = "wgpu-backend")]
#[cfg(not(feature = "resource-audit"))]
struct ReusableUpload {
    buffer: wgpu::Buffer,
    pending: Option<std::sync::mpsc::Receiver<Result<(), wgpu::BufferAsyncError>>>,
}

#[cfg(all(feature = "wgpu-backend", not(feature = "resource-audit")))]
#[derive(Default)]
struct PreuploadPool {
    available: std::collections::VecDeque<ReusableUpload>,
    // Count creations since the last pass boundary, including the input
    // currently owned by the encoder. A resized or failed primary can
    // only make us wait for a reusable mapping sooner.
    created: usize,
}

// A mapped file row may fault on first access. Validate while copying,
// without a second read of the source or any read from MAP_WRITE storage.
#[inline]
fn upload_row(dst: &mut [f32], source: &[f32]) -> bool {
    assert_eq!(dst.len(), source.len());
    let mut invalid = 0u32;
    for (out, &value) in dst.iter_mut().zip(source) {
        *out = value;
        invalid |= u32::from(!value.is_finite());
    }
    invalid == 0
}

#[test]
fn upload_row_preserves_bits_and_validates_every_tail() {
    for n in 1..80 {
        let mut src: Vec<_> = (0..n).map(|i| [0.,-0.,f32::MAX,f32::from_bits(1)][i%4]).collect();
        let mut dst=vec![1.;n];
        assert!(upload_row(&mut dst,&src));
        assert!(dst.iter().zip(&src).all(|(a,b)|a.to_bits()==b.to_bits()));
        for bad in [f32::INFINITY,f32::NEG_INFINITY,f32::from_bits(0x7fc00034)] {
            src[n-1]=bad;
            assert!(!upload_row(&mut dst,&src));
            assert!(dst.iter().zip(&src).all(|(a,b)|a.to_bits()==b.to_bits()));
        }
    }
}

/// Two small cores can share one expanded RGB allocation budget. The
/// second slot is useful on large halation halos and narrow edge tiles.
/// In-flight vectors belong to the writer and never appear here.
#[cfg(all(feature = "wgpu-backend", not(feature = "resource-audit")))]
#[derive(Default)]
struct ReadbackPool {
    slots: [Option<Vec<f32>>; 2],
    max_samples: usize,
}

#[cfg(all(feature = "wgpu-backend", not(feature = "resource-audit")))]
impl ReadbackPool {
    fn take(&mut self, samples: usize, expanded: usize) -> Option<Vec<f32>> {
        self.max_samples = self.max_samples.max(expanded.min(3 * 2048 * 2048));
        let best = self.slots.iter().enumerate()
            .filter_map(|(i,v)| v.as_ref().map(|d| (i,d.capacity())))
            .filter(|&(_,n)| n >= samples).min_by_key(|&(_,n)| n);
        if let Some((i,_)) = best { return self.slots[i].take(); }
        // Release incompatible storage before allocating a larger core.
        self.slots = Default::default();
        None
    }

    fn recycle(&mut self, data: Vec<f32>) {
        let capacity = data.capacity();
        if capacity == 0 || capacity > self.max_samples { return; }
        let used: usize = self.slots.iter().flatten().map(Vec::capacity).sum();
        if used + capacity <= self.max_samples {
            if let Some(slot) = self.slots.iter_mut().find(|v| v.is_none()) {
                *slot = Some(data);
                return;
            }
        }
        if self.slots.iter().flatten().all(|v| v.capacity() < capacity) {
            self.slots = [Some(data), None];
        }
    }
}

#[cfg(all(test, feature = "wgpu-backend", not(feature = "resource-audit")))]
#[test]
fn readback_pool_is_best_fit_and_never_exceeds_one_expanded_plane() {
    let mut pool = ReadbackPool::default();
    assert!(pool.take(90, 144).is_none());
    pool.recycle(Vec::with_capacity(90));
    pool.recycle(Vec::with_capacity(54));
    pool.recycle(Vec::with_capacity(53));
    assert_eq!(pool.slots.iter().flatten().map(Vec::capacity).sum::<usize>(), 144);
    assert_eq!(pool.take(50, 100).unwrap().capacity(), 54);
    assert_eq!(pool.take(80, 100).unwrap().capacity(), 90);
    pool.recycle(Vec::with_capacity(145));
    assert!(pool.take(1, 144).is_none());
    pool.recycle(Vec::with_capacity(10));
    assert!(pool.take(100, 144).is_none());
    assert!(pool.slots.iter().all(Option::is_none));
}

#[cfg(feature = "wgpu-backend")]
pub struct WgpuBackend {
    tables: spectral_tables::DeviceTables,
    #[cfg(feature = "resource-audit")]
    audit_device_id: Option<u64>,
    #[cfg(feature = "resource-audit")]
    audit_pending_writes: std::sync::Arc<std::sync::atomic::AtomicBool>,
    device: wgpu::Device,
    queue: wgpu::Queue,
    vk_pipeline_cache: Option<wgpu::PipelineCache>,
    vk_pipeline_cache_path: Option<std::path::PathBuf>,
    vk_cache_flush_scheduled: std::sync::Arc<std::sync::atomic::AtomicU8>,
    #[cfg(not(feature = "resource-audit"))]
    preupload_pool: std::sync::Mutex<PreuploadPool>,
    #[cfg(not(feature = "resource-audit"))]
    readback_pool: std::sync::Mutex<ReadbackPool>,
    /// Shared WGSL modules may expose several compute entry points.
    pipeline_cache: std::sync::Mutex<PipelineMap>,
    /// Human-readable adapter name, surfaced in mobile GPU diagnostics.
    adapter_name: String,
    #[cfg(not(any(debug_assertions, test, feature = "resource-audit")))]
    adreno_vulkan: bool,
    /// Total command-buffer submissions since process start. Mobile preview
    /// diagnostics read the per-frame delta to prove real GPU execution.
    submits: std::sync::atomic::AtomicU64,
    healthy: std::sync::Arc<std::sync::atomic::AtomicBool>,
    startup_self_test_passed: bool,
    startup_deadline: Option<std::time::Instant>,
    direct_mapping: bool,
    batch_pressure: startup::BatchPressure,
    completion_uncertain: std::sync::atomic::AtomicBool,
    in_flight: std::sync::atomic::AtomicUsize,
    execution: std::sync::Mutex<()>,
}

/// A submitted command owns its uncertainty until all mappings complete.
/// Unwinding after submit/map setup cannot silently authorize a CPU overlap.
#[cfg(feature = "wgpu-backend")]
struct SubmittedWork<'a> {
    healthy: &'a std::sync::atomic::AtomicBool,
    completion_uncertain: &'a std::sync::atomic::AtomicBool,
    in_flight: Option<&'a std::sync::atomic::AtomicUsize>,
    completed: bool,
    #[cfg(feature = "resource-audit")]
    owner: Option<crate::resource_audit::resident_owners::Owner>,
    #[cfg(feature = "resource-audit")]
    pending_writes: Option<&'a std::sync::atomic::AtomicBool>,
}
#[cfg(feature = "wgpu-backend")]
impl SubmittedWork<'_> {
    fn release_ticket(&mut self) {
        if let Some(count) = self.in_flight.take() {
            count.fetch_sub(1, std::sync::atomic::Ordering::SeqCst);
        }
    }
    fn complete(&mut self) {
        // Maps are now confirmed. A simultaneous driver failure still makes
        // this result unusable but does not make the completed work pending.
        self.completed = true;
        self.release_ticket();
        #[cfg(feature = "resource-audit")]
        if let Some(owner) = &mut self.owner { owner.complete(); }
        #[cfg(feature = "resource-audit")]
        if let Some(pending) = self.pending_writes { pending.store(false, std::sync::atomic::Ordering::Release); }
        assert!(self.healthy.load(std::sync::atomic::Ordering::Acquire), "GPU_DEVICE_RETIRED");
    }
}

#[cfg(feature = "wgpu-backend")]
impl Drop for SubmittedWork<'_> {
    fn drop(&mut self) {
        if !self.completed {
            self.completion_uncertain.store(true, std::sync::atomic::Ordering::Release);
            self.healthy.store(false, std::sync::atomic::Ordering::Release);
            // Publish quarantine before making this ticket disappear.
            self.release_ticket();
        }
    }
}

#[cfg(feature = "wgpu-backend")]
type PipelineMap = std::collections::HashMap<(usize, usize, &'static str), CachedPipelineRef>;

#[cfg(feature = "wgpu-backend")]
fn only_when_adapter_allowed<T>(allowed: bool, create: impl FnOnce() -> Option<T>) -> Option<T> {
    if allowed { create() } else { None }
}

#[cfg(feature = "wgpu-backend")]
impl WgpuBackend {
    pub fn new() -> Option<Self> {
        Self::new_with_adapter_filter(|_| true)
    }

    /// Select an adapter before creating a device. The default constructor remains unrestricted.
    pub fn new_with_adapter_filter(accept: impl FnOnce(&wgpu::AdapterInfo) -> bool + Send + 'static) -> Option<Self> {
        Self::try_new_with_adapter_filter(accept).ok()
    }

    pub fn try_new_with_adapter_filter(accept: impl FnOnce(&wgpu::AdapterInfo) -> bool + Send + 'static) -> Result<Self, InitFailure> {
        let timeout = std::time::Duration::from_secs(6);
        let deadline = std::time::Instant::now() + timeout;
        let backend = startup::bounded_init(timeout, move || Self::initialize(accept, deadline))?;
        // CPU Vulkan JITs on the host can still be compiling the first FIR
        // when a short-lived process exits. Own the software probe until it
        // has drained, retaining per-map deadlines and isolated counters.
        // Android rejects CPU adapters and always uses the hard deadline.
        #[cfg(not(target_os="android"))]
        if !backend.startup_self_test_passed {
            return std::thread::Builder::new().name("film-software-probe".into())
                .spawn(move || backend.verify_startup())
                .map_err(|_|InitFailure::Device)?
                .join().unwrap_or(Err(InitFailure::SelfTest));
        }
        Ok(backend)
    }

    fn initialize(accept: impl FnOnce(&wgpu::AdapterInfo) -> bool, deadline: std::time::Instant) -> Result<Self, InitFailure> {
        // wgpu-core handle IDs are scoped to an Instance. Keep all backend
        // devices in one registry so equality in TLS / parked-pass guards
        // can never alias the first device of an unrelated registry.
        static INSTANCE: std::sync::OnceLock<wgpu::Instance> = std::sync::OnceLock::new();
        let instance = INSTANCE.get_or_init(|| wgpu::Instance::new(&wgpu::InstanceDescriptor {
            backends: wgpu::Backends::PRIMARY,
            ..Default::default()
        }));

        let adapter = poll_init(instance.request_adapter(&wgpu::RequestAdapterOptions {
            power_preference: wgpu::PowerPreference::HighPerformance,
            compatible_surface: None,
            force_fallback_adapter: false,
        })).ok_or(InitFailure::Timeout)?.ok_or(InitFailure::NoAdapter)?;

        if std::time::Instant::now() >= deadline { return Err(InitFailure::Timeout); }
        let adapter_info = adapter.get_info();
        let adapter_limits = only_when_adapter_allowed(accept(&adapter_info), || Some(adapter.limits()))
            .ok_or(InitFailure::UnsupportedAdapter)?;
        let limits = buffer_compute_limits(&adapter_limits, true).ok_or(InitFailure::Limits)?;
        let (device, queue) = {
            // MAPPABLE_PRIMARY_BUFFERS lets the input/output STORAGE buffers also
            // be MAP_WRITE / MAP_READ, so they map directly for a zero-copy
            // upload/readback. On unified-memory GPUs this skips the slow
            // Private↔Shared staging blits (~0.5 GB/s) that otherwise dominate the
            // per-frame cost. No-op (falls back to the blit path) if unsupported.
            let available = adapter.features();
            let mut opt_feats = wgpu::Features::PIPELINE_CACHE & available;
            let direct = adapter_info.device_type == wgpu::DeviceType::IntegratedGpu;
            // Exercise the mobile map/readback path under software Vulkan
            // only on opt-in debug hosts. Android capability policy is fixed.
            #[cfg(all(debug_assertions, not(target_os = "android")))]
            let direct = direct || (adapter_info.device_type == wgpu::DeviceType::Cpu
                && adapter_info.backend == wgpu::Backend::Vulkan
                && std::env::var("FILMROOM_GPU_TEST_DIRECT").as_deref() == Ok("1"));
            if direct {
                opt_feats |= wgpu::Features::MAPPABLE_PRIMARY_BUFFERS & available;
            }
            if std::time::Instant::now() >= deadline { return Err(InitFailure::Timeout); }
            poll_init(adapter.request_device(
                &wgpu::DeviceDescriptor {
                    label: Some("spektrafilm"),
                    required_features: opt_feats,
                    required_limits: limits,
                    memory_hints: wgpu::MemoryHints::Performance,
                },
                None,
            )).ok_or(InitFailure::Timeout)?.map_err(|_| InitFailure::Device)?
        };
        if std::time::Instant::now() >= deadline { return Err(InitFailure::Timeout); }
        let healthy = startup::watch_device(&device);

        let (vk_pipeline_cache, vk_pipeline_cache_path) = if device
            .features()
            .contains(wgpu::Features::PIPELINE_CACHE)
        {
            let path = pipeline_cache_file(&adapter_info);
            let initial = path.as_ref().and_then(|p| {
                let meta = std::fs::metadata(p).ok()?;
                if meta.len() == 0 || meta.len() > 16 * 1024 * 1024 {
                    return None;
                }
                std::fs::read(p).ok()
            });
            // SAFETY: `initial` is either `None` or bytes previously returned by
            // `PipelineCache::get_data()` for this adapter fingerprint; `fallback: true`
            // safely creates an empty cache if the driver rejects stale/corrupt data.
            let cache = unsafe {
                device.create_pipeline_cache(&wgpu::PipelineCacheDescriptor {
                    label: Some("spektrafilm_vk_cache"),
                    data: initial.as_deref(),
                    fallback: true,
                })
            };
            (Some(cache), path)
        } else {
            (None, None)
        };

        tracing::info!(
            adapter = adapter_info.name,
            backend = ?adapter_info.backend,
            vk_pipeline_cache = vk_pipeline_cache.is_some(),
            "wgpu backend initialized"
        );

        let direct_mapping = device.features().contains(wgpu::Features::MAPPABLE_PRIMARY_BUFFERS);
        let backend = Self {
            #[cfg(feature = "resource-audit")]
            audit_device_id: crate::resource_audit::observed_owners::identity(),
            #[cfg(feature = "resource-audit")]
            audit_pending_writes: std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false)),
            tables: spectral_tables::DeviceTables::new(&device),
            device,
            queue,
            vk_pipeline_cache,
            vk_pipeline_cache_path,
            vk_cache_flush_scheduled: std::sync::Arc::new(std::sync::atomic::AtomicU8::new(0)),
            #[cfg(not(feature = "resource-audit"))]
            preupload_pool: Default::default(),
            #[cfg(not(feature = "resource-audit"))]
            readback_pool: std::sync::Mutex::default(),
            pipeline_cache: std::sync::Mutex::new(std::collections::HashMap::new()),
            adapter_name: adapter_info.name.clone(),
            #[cfg(not(any(debug_assertions, test, feature = "resource-audit")))]
            adreno_vulkan: adapter_info.backend == wgpu::Backend::Vulkan
                && adapter_info.vendor == 0x5143 && adapter_info.name.contains("Adreno"),
            submits: std::sync::atomic::AtomicU64::new(0),
            healthy,
            startup_self_test_passed: false,
            startup_deadline: Some(deadline),
            direct_mapping,
            batch_pressure: startup::BatchPressure::default(),
            completion_uncertain: std::sync::atomic::AtomicBool::new(false),
            in_flight: std::sync::atomic::AtomicUsize::new(0),
            execution: std::sync::Mutex::new(()),
        };
        #[cfg(not(target_os="android"))]
        if adapter_info.device_type == wgpu::DeviceType::Cpu {
            let mut backend = backend;
            backend.startup_deadline = None;
            return Ok(backend);
        }
        backend.verify_startup()
    }

    fn verify_startup(mut self) -> Result<Self,InitFailure> {
        if !self.is_healthy() { return Err(InitFailure::Device); }
        if !self.startup_check() { return Err(InitFailure::SelfTest); }
        #[cfg(all(target_os="android", not(feature="resource-audit")))]
        if self.direct_mapping {
            self.direct_mapping = self.compare_mapping_paths();
            if !self.is_healthy() { return Err(InitFailure::Device); }
        }
        if self.startup_expired() { return Err(InitFailure::Timeout); }
        self.startup_deadline = None;
        self.startup_self_test_passed = true;
        Ok(self)
    }

    fn startup_expired(&self) -> bool {
        self.startup_deadline.is_some_and(|end|std::time::Instant::now()>=end)
    }

    pub fn startup_self_test_passed(&self) -> bool { self.startup_self_test_passed }

    fn create_compute_shader(&self, shader_source: &'static str) -> wgpu::ShaderModule {
        let desc = wgpu::ShaderModuleDescriptor {
            label: Some("compute_shader"),
            source: wgpu::ShaderSource::Wgsl(Cow::Borrowed(shader_source)),
        };
        #[cfg(not(any(debug_assertions, test, feature = "resource-audit")))]
        if self.adreno_vulkan && shader_contracts::guarded(shader_source) {
            // SAFETY: shader_contracts lists each reviewed static source,
            // including all alternate entry points. They check physical
            // binding lengths before any dynamic storage access, cover
            // fixed local arrays and mask/bound dynamic vector lanes. New
            // or unreviewed sources retain both runtime checks. The three
            // paired FIR loops alone were separately proven bounded by
            // 513 taps and the conditional two-word accumulation suffix.
            let checks = wgpu::ShaderRuntimeChecks {
                bounds_checks: false,
                force_loop_bounding: !matches!(shader_source,
                    ORIGINAL_FIR_H | ORIGINAL_FIR_V | ORIGINAL_FIR_ACCUMULATE),
            };
            return unsafe { self.device.create_shader_module_trusted(desc, checks) };
        }
        self.device.create_shader_module(desc)
    }

    fn schedule_pipeline_cache_flush(&self) {
        use std::sync::atomic::{AtomicU64, Ordering};
        const IDLE: u8 = 0;
        const RUNNING: u8 = 1;
        const DIRTY: u8 = 2;
        static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

        let (Some(cache), Some(path)) = (self.vk_pipeline_cache.clone(), self.vk_pipeline_cache_path.clone()) else {
            return;
        };
        loop {
            match self.vk_cache_flush_scheduled.load(Ordering::Acquire) {
                IDLE => {
                    if self
                        .vk_cache_flush_scheduled
                        .compare_exchange(IDLE, RUNNING, Ordering::AcqRel, Ordering::Acquire)
                        .is_ok()
                    {
                        break;
                    }
                }
                RUNNING => {
                    if self
                        .vk_cache_flush_scheduled
                        .compare_exchange(RUNNING, DIRTY, Ordering::AcqRel, Ordering::Acquire)
                        .is_ok()
                    {
                        return;
                    }
                }
                _ => return,
            }
        }
        let state = self.vk_cache_flush_scheduled.clone();
        let spawned = std::thread::Builder::new()
            .name("vk-cache-save".into())
            .stack_size(256 * 1024)
            .spawn(move || loop {
                std::thread::sleep(std::time::Duration::from_millis(300));
                state.store(RUNNING, Ordering::Release);
                if let Some(bytes) = cache.get_data() {
                    if !bytes.is_empty() && bytes.len() <= 16 * 1024 * 1024 {
                        if let Some(parent) = path.parent() {
                            let _ = std::fs::create_dir_all(parent);
                        }
                        let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
                        let tmp = path.with_extension(format!("tmp.{}.{seq}", std::process::id()));
                        if std::fs::write(&tmp, &bytes).is_ok() {
                            if std::fs::rename(&tmp, &path).is_err() {
                                let _ = std::fs::remove_file(&tmp);
                            }
                        } else {
                            let _ = std::fs::remove_file(&tmp);
                        }
                    }
                }
                if state
                    .compare_exchange(RUNNING, IDLE, Ordering::AcqRel, Ordering::Acquire)
                    .is_ok()
                {
                    break;
                }
            });
        if spawned.is_err() {
            self.vk_cache_flush_scheduled.store(IDLE, Ordering::Release);
        }
    }

    /// Human-readable GPU adapter name (e.g. for mobile diagnostics).
    pub fn adapter_name(&self) -> &str {
        &self.adapter_name
    }

    /// Monotonic count of GPU command-buffer submissions on this backend.
    pub fn submits(&self) -> u64 {
        self.submits.load(std::sync::atomic::Ordering::Relaxed)
    }

    /// Whether the device maps primary buffers directly (no readback staging
    /// buffer). Used by the export memory gate's residency estimate.
    pub fn mappable_primary_buffers(&self) -> bool {
        self.direct_mapping
    }

    #[cfg(not(feature = "resource-audit"))]
    #[must_use]
    pub fn export_tile_scope(&self, max_pixels: u64) -> impl Drop + use<> {
        self.export_tile_scope_with_capture(max_pixels, 0)
    }

    /// On a direct map the density samples follow the expanded RGB image.
    /// Their count varies by a few texels at seams. Use only the tail already
    /// charged by the negative assembly, never inflate the other planes.
    #[cfg(not(feature = "resource-audit"))]
    #[must_use]
    pub fn export_tile_scope_with_capture(&self, max_pixels: u64, max_samples: u64) -> impl Drop + use<> {
        let align = wgpu::MAP_ALIGNMENT;
        let bytes = max_pixels
            .checked_mul(12)
            .and_then(|v| v.checked_add(align - 1))
            .map(|v| v & !(align - 1))
            .filter(|&v| v <= self.max_storage_buffer_binding_size() && v <= self.device.limits().max_buffer_size)
            .unwrap_or(0);
        let scope = export_tiles::begin_export(&self.device, bytes);
        if bytes > 0 && max_samples > 0 && self.mappable_primary_buffers()
            && let Some(total) = max_pixels.checked_add(max_samples)
                .and_then(|n| n.checked_mul(12))
                .and_then(|n| n.checked_next_multiple_of(align))
                .filter(|&n| n <= self.max_storage_buffer_binding_size().min(self.device.limits().max_buffer_size))
        {
            export_tiles::reserve_output(&self.device, total);
        }
        scope
    }

    /// Physical preview kernels and uniforms only. No input, output, scratch
    /// or staging plane survives a tile, including on cancellation.
    #[cfg(not(feature = "resource-audit"))]
    #[must_use]
    pub fn preview_constants_scope(&self) -> impl Drop + use<> {
        export_tiles::constants(&self.device)
    }

    /// Scoped plane + constant pool for streaming physical halation strips.
    /// Reuses scalar strip buffers across dispatches and drops them at scope exit.
    #[cfg(not(feature = "resource-audit"))]
    #[must_use]
    pub fn export_physical_scope(&self) -> impl Drop + use<> {
        export_tiles::physical(&self.device)
    }

    /// Drop parked scalar strip planes in the current physical scope while
    /// preserving cached immutable kernels and uniforms.
    #[cfg(not(feature = "resource-audit"))]
    pub fn release_physical_surfaces(&self) {
        export_tiles::discard_surfaces(&self.device);
    }

    /// Release any idle or pending preupload mapping, outside the pool lock.
    pub fn clear_preupload_pool(&self) {
        #[cfg(not(feature = "resource-audit"))]
        {
            let old = self.preupload_pool.lock().ok().map(|mut p| std::mem::take(&mut *p));
            for upload in old.into_iter().flat_map(|p| p.available) {
                if upload.pending.is_none_or(|rx| matches!(rx.try_recv(),
                    Ok(Ok(())) | Err(std::sync::mpsc::TryRecvError::Empty))) {
                    upload.buffer.unmap();
                }
            }
            export_tiles::release_uploads(&self.device);
            if let Ok(mut pool) = self.readback_pool.lock() { *pool = ReadbackPool::default(); }
        }
    }

    /// Two rotating primaries cover the queued and completing tile. Keep
    /// a pending mapping until its turn, even on late callback delivery.
    #[cfg(not(feature = "resource-audit"))]
    pub(super) fn retire_preupload_buffer(
        &self, buffer: AuditBuffer, _execution: &std::sync::MutexGuard<'_, ()>,
    ) {
        if !self.is_healthy() || !buffer.usage().contains(wgpu::BufferUsages::MAP_WRITE)
            || !self.preupload_pool.lock().is_ok_and(|p| p.available.len() < 2)
        {
            return;
        }
        let (tx, rx) = std::sync::mpsc::channel();
        buffer.slice(..).map_async(wgpu::MapMode::Write, move |r| { let _ = tx.send(r); });
        self.device.poll(wgpu::Maintain::Poll);
        let pending = match rx.try_recv() {
            Ok(Ok(())) => None,
            Err(std::sync::mpsc::TryRecvError::Empty) => Some(rx),
            _ => return,
        };
        if self.is_healthy() && let Ok(mut pool) = self.preupload_pool.lock() && pool.available.len() < 2 {
            pool.available.push_back(ReusableUpload { buffer, pending });
            return;
        }
        buffer.unmap();
    }

    #[cfg(not(feature = "resource-audit"))]
    fn mapped_input(&self, bytes: u64, min_bytes: u64, file_primary: bool) -> Option<(wgpu::Buffer, bool)> {
        use wgpu::BufferUsages as Usage;
        let map_size = bytes.checked_next_multiple_of(wgpu::MAP_ALIGNMENT)?;
        let limit = self.max_storage_buffer_binding_size().min(self.device.limits().max_buffer_size);
        if bytes == 0 || map_size > limit || !self.is_healthy() { return None; }
        let mut usage = Usage::MAP_WRITE | Usage::COPY_SRC;
        if self.mappable_primary_buffers() { usage |= Usage::STORAGE | Usage::COPY_DST; }
        let old = self.preupload_pool.lock().ok().and_then(|mut p| {
            // The parallel reader can arrive *before* the current encoder
            // retires its input. Then the only available mapping is N-1,
            // whose submission is already on the queue. Its map never
            // depends on N's submit or the main thread completing readback.
            // Two retired slots suffice even on a three-primary ring. The
            // third is the current upload. Grow only on a late callback.
            let full = p.created >= 2 + usize::from(file_primary) || p.available.len() == 2;
            p.available.pop_front().map(|v| (v, full))
        });
        if let Some((ReusableUpload {buffer, pending}, full)) = old {
            let ready = if let Some(rx) = pending {
                self.device.poll(wgpu::Maintain::Poll);
                match rx.try_recv() {
                    Ok(Ok(())) => Some(true),
                    Err(std::sync::mpsc::TryRecvError::Empty) if full => {
                        // All prepaid primaries are now accounted for.
                        // No pool or execution lock is held during the poll.
                        self.await_maps(&rx, 1);
                        Some(true)
                    }
                    Err(std::sync::mpsc::TryRecvError::Empty) => {
                        // N+1 can start filling another primary. Keep N at
                        // the head so its descriptor IDs are reused next.
                        if let Ok(mut pool) = self.preupload_pool.lock() && pool.available.len() < 2 {
                            pool.available.push_front(ReusableUpload { buffer: buffer.clone(), pending: Some(rx) });
                            None
                        } else { Some(false) }
                    }
                    _ => None, // Failed mapping is already unmapped.
                }
            } else { Some(true) };
            if ready == Some(true) && buffer.size() >= map_size && buffer.usage() == usage {
                return Some((buffer, true));
            }
            if ready.is_some() { buffer.unmap(); }
        }
        if let Ok(mut pool) = self.preupload_pool.lock() {
            pool.created = pool.created.saturating_add(1);
        }
        let min_aligned = min_bytes.checked_next_multiple_of(wgpu::MAP_ALIGNMENT).unwrap_or(0);
        let size = map_size.max(min_aligned.min(limit / wgpu::MAP_ALIGNMENT * wgpu::MAP_ALIGNMENT));
        Some((self.device.census_create_buffer(&wgpu::BufferDescriptor {
            label:Some("next_export_input"), size, usage, mapped_at_creation:true,
        }), false))
    }

    /// Read the source straight into an independently mapped upload. The
    /// callback can only borrow the real payload, never the padding. Seal
    /// the finite check before unmapping. On unsupported devices keep the
    /// ordinary CPU owner instead.
    pub fn preupload_export_with<E>(
        &self, pixel_count: usize, min_bytes: u64, fill: impl FnOnce(&mut [f32]) -> Result<(), E>,
    ) -> Result<crate::ExportInput, E> {
        let samples = pixel_count.checked_mul(3).expect("export shape overflow");
        #[cfg(feature = "resource-audit")]
        let _ = min_bytes;
        #[cfg(not(feature = "resource-audit"))]
        let acquire = std::time::Instant::now();
        #[cfg(not(feature = "resource-audit"))]
        if let Some((buffer, reused)) = (samples as u64).checked_mul(4)
            .and_then(|n| self.mapped_input(n, min_bytes, false)) {
            let start = std::time::Instant::now();
            let result = {
                let size = (samples as u64 * 4).next_multiple_of(wgpu::MAP_ALIGNMENT);
                let mut view = buffer.slice(..size).get_mapped_range_mut();
                let data = bytemuck::cast_slice_mut(&mut view[..samples * 4]);
                fill(data).map(|()| crate::finite_f32(data))
            };
            buffer.unmap();
            let finite = result?;
            let mut input = crate::ExportInput::seal(Vec::new(), finite);
            input.samples = samples;
            if finite { input.ready.set(Some((self.device.clone(),buffer))); }
            input.upload_ms = start.elapsed().as_secs_f64()*1000.;
            input.map_acquire_ms = start.duration_since(acquire).as_secs_f64()*1000.;
            input.map_fill_ms = input.upload_ms;
            input.mapping_reused = Some(reused);
            return Ok(input);
        }
        let mut data = vec![0.; samples];
        fill(&mut data)?;
        Ok(data.into())
    }

    /// Strides are in f32 values. Check each CPU row while still cache-hot,
    /// never re-read a write-combined Vulkan upload to validate its data.
    pub fn preupload_export_rows(
        &self, src: &[f32], stride: usize, width: usize, height: usize, min_bytes: u64,
    ) -> Option<crate::ExportInput> {
        self.preupload_rows(src, stride, width, height, min_bytes, false)
    }

    /// A private file mapping replaces the CPU input Vec. Its reserved
    /// 12 B/pixel may instead cover one extra MAP_WRITE primary while the
    /// GPU still owns the previous two. Strips and verified reads never
    /// use this route, and no additional GPU work is put in flight.
    pub fn preupload_export_file_rows(
        &self, src: &[f32], stride: usize, width: usize, height: usize, min_bytes: u64,
    ) -> Option<crate::ExportInput> {
        self.preupload_rows(src, stride, width, height, min_bytes, true)
    }

    fn preupload_rows(&self, src: &[f32], stride: usize, width: usize, height: usize,
        min_bytes: u64, mapped_file: bool) -> Option<crate::ExportInput> {
        let row = width.checked_mul(3)?;
        let samples = row.checked_mul(height)?;
        if row == 0 || stride < row || (height.checked_sub(1)?).checked_mul(stride)?
            .checked_add(row)? > src.len() { return None; }
        let fill = |dst: &mut [f32]| {
            // Disjoint bands only borrow CPU slices. The producer remains
            // the sole owner of the outstanding map and validates every row.
            let copy = |(first, rows): (usize, &mut [f32])| {
                let mut valid = true;
                for (out, input) in rows.chunks_exact_mut(row).zip(src[first*stride..].chunks(stride)) {
                    let data = &input[..row];
                    valid &= upload_row(out, data);
                }
                valid
            };
            let bands = crate::PreviewBands::for_pixels(samples / 3);
            if bands.stripes() == 1 || height < 3 { return copy((0, dst)); }
            let invalid = std::sync::atomic::AtomicBool::new(false);
            let lines = height.div_ceil(bands.stripes());
            let jobs = dst.chunks_mut(row * lines).enumerate()
                .map(|(i, rows)| (i*lines, rows)).collect();
            bands.run_many(jobs, |job| {
                if !copy(job) { invalid.store(true, std::sync::atomic::Ordering::Relaxed); }
            });
            !invalid.into_inner()
        };
        #[cfg(feature = "resource-audit")]
        let _ = (min_bytes, mapped_file);
        #[cfg(not(feature = "resource-audit"))]
        {
            let bytes = u64::try_from(samples).ok()?.checked_mul(4)?;
            let start = std::time::Instant::now();
            let file_primary = mapped_file && bytes <= min_bytes && self.mappable_primary_buffers();
            if let Some((buffer,reused)) = self.mapped_input(bytes, min_bytes, file_primary) {
                let acquired = std::time::Instant::now();
                let finite = {
                    let mut view = buffer.slice(..bytes.next_multiple_of(wgpu::MAP_ALIGNMENT)).get_mapped_range_mut();
                    fill(bytemuck::cast_slice_mut(&mut view[..samples * 4]))
                };
                buffer.unmap();
                let mut input = crate::ExportInput::seal(Vec::new(), finite);
                input.samples = samples;
                if finite { input.ready.set(Some((self.device.clone(),buffer))); }
                input.upload_ms = start.elapsed().as_secs_f64()*1000.;
                input.map_acquire_ms = acquired.duration_since(start).as_secs_f64()*1000.;
                input.map_fill_ms = input.upload_ms - input.map_acquire_ms;
                input.mapping_reused = Some(reused);
                input.file_primary = file_primary;
                return Some(input);
            }
        }
        let mut data = vec![0.; samples];
        let finite = fill(&mut data);
        Some(crate::ExportInput::seal(data, finite))
    }

    /// Called only once the consumer has finished writing this core.
    pub fn recycle_export_rgb(&self, _data: Vec<f32>) {
        #[cfg(not(feature = "resource-audit"))]
        if let Ok(mut pool) = self.readback_pool.lock() { pool.recycle(_data); }
    }

    #[cfg(not(feature = "resource-audit"))]
    fn copy_export_window(&self, pixels: &[f32], size: [u32; 2], core: [u32; 4]) -> Option<Vec<f32>> {
        let count = (core[2] as usize).checked_mul(core[3] as usize)?.checked_mul(3)?;
        let spare = self.readback_pool.lock().ok()
            .and_then(|mut p| p.take(count, pixels.len())).unwrap_or_default();
        crate::preview_io::read_export_core(pixels, size, core, spare)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn copy_export_rgb(&self, pixels: &[f32]) -> Vec<f32> {
        let old = self.readback_pool.lock().ok().and_then(|mut p| p.take(pixels.len(), pixels.len()));
        let Some(mut data) = old.filter(|v| v.capacity() >= pixels.len()) else {
            return pixels.to_vec();
        };
        data.resize(pixels.len(), 0.);
        let bands = crate::PreviewBands::for_pixels(pixels.len() / 3);
        if bands.stripes() > 1 {
            let n = pixels.len().div_ceil(bands.stripes());
            let jobs = data.chunks_mut(n).zip(pixels.chunks(n)).collect();
            bands.run_many(jobs, |(out, src)| out.copy_from_slice(src));
        } else {
            data.copy_from_slice(pixels);
        }
        data
    }

    pub fn preupload_export(&self, values: impl Into<crate::ExportInput>) -> crate::ExportInput {
        self.preupload_export_sized(values, 0)
    }

    /// The CPU fallback remains available for borrowed, caller-filled data.
    pub fn preupload_export_sized(
        &self, values: impl Into<crate::ExportInput>, min_bytes: u64,
    ) -> crate::ExportInput {
        #[cfg(feature="resource-audit")]
        { let _ = min_bytes; values.into() }
        #[cfg(not(feature="resource-audit"))]
        {
            let mut input = values.into();
            if !input.all_finite() || input.ready.get_mut().is_some() || input.cpu_data().is_none() { return input; }
            let n = input.len() as u64 * 4;
            let t=std::time::Instant::now();
            let Some((buffer,reused)) = self.mapped_input(n, min_bytes, false) else { return input; };
            input.map_acquire_ms = t.elapsed().as_secs_f64()*1000.;
            input.mapping_reused = Some(reused);
            let mapped = n.next_multiple_of(wgpu::MAP_ALIGNMENT);
            buffer.slice(..mapped).get_mapped_range_mut()[..n as usize]
                .copy_from_slice(bytemuck::cast_slice(&input));
            buffer.unmap();
            input.ready.set(Some((self.device.clone(),buffer)));
            input.upload_ms=t.elapsed().as_secs_f64()*1000.;
            input.map_fill_ms = input.upload_ms - input.map_acquire_ms;
            input
        }
    }

    /// The device's max single storage-buffer binding size (bytes). One full-res
    /// RGB f32 frame (width*height*3*4) must fit under this to be bound as a
    /// storage buffer; many mobile adapters cap this well below `max_buffer_size`.
    pub fn max_storage_buffer_binding_size(&self) -> u64 {
        self.device.limits().max_storage_buffer_binding_size as u64
    }

    /// A failed/expired device is never reused in this process. This does not
    /// claim that a driver call itself is preemptible. A driver-level hang
    /// can still require process recovery.
    pub fn is_healthy(&self) -> bool {
        self.healthy.load(std::sync::atomic::Ordering::Acquire)
    }

    /// A driver callback can retire the device while another thread still
    /// owns a pending readback. Block fallback immediately, including the gap
    /// before a dropped ticket makes quarantine permanent. Load the sticky
    /// flag last to pair with release_ticket on the final outstanding job.
    pub fn completion_uncertain(&self) -> bool {
        use std::sync::atomic::Ordering;
        (!self.healthy.load(Ordering::SeqCst) && self.in_flight.load(Ordering::SeqCst) != 0)
            || self.completion_uncertain.load(Ordering::Acquire)
    }

    fn submit_tracked(&self, command: AuditCommandBuffer) -> SubmittedWork<'_> {
        // A late driver return cannot start another synthetic submission.
        assert!(!self.startup_expired(), "GPU_STARTUP_EXPIRED");
        assert!(self.is_healthy(), "GPU_DEVICE_RETIRED");
        // A panic inside queue.submit has an unknown acceptance boundary, so
        // conservatively retain the same sticky failure as a map timeout.
        #[cfg(feature = "resource-audit")]
        let (command, owner) = {
            let owner = command.owner.transfer(crate::resource_audit::resident_owners::Kind::Submission);
            owner.absorb_queue_writes();
            (command.raw, owner)
        };
        // Register before the last health check. The callback either wins
        // here (no submit), or all other callers observe the pending ticket.
        use std::sync::atomic::Ordering;
        self.in_flight.fetch_add(1, Ordering::SeqCst);
        if !self.healthy.load(Ordering::SeqCst) {
            self.in_flight.fetch_sub(1, Ordering::SeqCst);
            panic!("GPU_DEVICE_RETIRED");
        }
        let submission = SubmittedWork { healthy: &self.healthy, completion_uncertain: &self.completion_uncertain,
            in_flight: Some(&self.in_flight), completed: false,
            #[cfg(feature = "resource-audit")]
            owner: Some(owner),
            #[cfg(feature = "resource-audit")]
            pending_writes: Some(&self.audit_pending_writes),
        };
        { let _span = failure_trace::Span::new(failure_trace::Step::Submit);
        self.queue.submit(Some(command)); }
        self.record_submit();
        submission
    }

    /// Number of actual submissions by this calling worker thread. Interleaved
    /// preview/export work on other threads is never attributed to this job.
    /// Native host-side overhead; upload is a subset of setup. Map waits
    /// are excluded here and counted once in thread_batch_ms.
    pub fn thread_tile_ms(&self) -> [f64;3] { THREAD_TILE_MS.with(|m| m.get()) }

    fn add_tile_ms(i: usize, t: std::time::Instant) {
        THREAD_TILE_MS.with(|m| {
            let mut totals = m.get();
            totals[i] += t.elapsed().as_secs_f64() * 1000.;
            m.set(totals);
        });
    }
    pub fn thread_transfer_ms(&self) -> [f64;3] { THREAD_TRANSFER_MS.with(|m|m.get()) }

    // Setup includes upload. Submission-to-map waits and queue admission
    // are measured separately, including between paired FIR fences.
    fn record_transfer(setup_ms:f64, upload_ms:f64, readback:std::time::Instant) {
        THREAD_TRANSFER_MS.with(|v| {
            let mut t = v.get();
            t[0] += setup_ms;
            t[1] += upload_ms;
            t[2] += readback.elapsed().as_secs_f64()*1000.;
            v.set(t);
        });
    }

    /// Cumulative submit-to-map wall time on this calling thread.
    /// Category 0 is all submits and 1..4 are density, DIR, grain, output.
    pub fn thread_batch_ms(&self) -> [f64;5] { THREAD_BATCH_MS.with(|m|m.get()) }
    /// Submit-to-map wall time by stage on this worker. Take deltas around
    /// one frame; the waits include driver and host synchronization time.
    /// Front + camera + global-field convolutions, halation, density, DIR,
    /// grain, print, scan + glare, output.
    pub fn thread_preview_ms(&self) -> [f64;8] { THREAD_PREVIEW_MS.with(|m|m.get()) }

    /// Same eight stage groups as thread_preview_ms. A joined batch
    /// belongs to its completion point and is counted exactly once.
    pub fn thread_preview_counts(&self) -> [u64;8] { THREAD_PREVIEW_COUNTS.with(|v|v.get()) }

    /// Longest confirmed submit-to-map interval on this worker since
    /// the previous take. Clear before entering a detail render.
    pub fn take_preview_longest_ms(&self) -> f64 { THREAD_PREVIEW_LONGEST.with(|v|v.replace(0.)) }

    fn record_batch(stage:ResidentStage, ms:f64) {
        THREAD_PREVIEW_MS.with(|v| {
            let mut totals = v.get();
            let index = match stage {
                ResidentStage::Front | ResidentStage::CameraOptics => 0,
                ResidentStage::Halation => 1,
                ResidentStage::FilmLog | ResidentStage::FilmDensity => 2,
                ResidentStage::Dir => 3,
                ResidentStage::Grain => 4,
                ResidentStage::Print => 5,
                ResidentStage::Scan | ResidentStage::Glare => 6,
                ResidentStage::Output => 7,
            };
            THREAD_PREVIEW_COUNTS.with(|v| {
                let mut n = v.get();
                n[index] = n[index].saturating_add(1);
                v.set(n);
            });
            THREAD_PREVIEW_LONGEST.with(|v| v.set(v.get().max(ms)));
            totals[index] += ms;
            v.set(totals);
        });
        THREAD_BATCH_MS.with(|v|{
            let mut totals=v.get();
            totals[0]+=ms;
            match stage {
                ResidentStage::FilmDensity=>totals[1]+=ms, ResidentStage::Dir=>totals[2]+=ms,
                ResidentStage::Grain=>totals[3]+=ms, ResidentStage::Output=>totals[4]+=ms, _=>{}
            }
            v.set(totals);
        });
    }
    /// [descriptor attempts in tile scopes, unkeyable descriptors, hits].
    pub fn thread_binding_counts(&self) -> [u64; 3] {
        #[cfg(not(feature = "resource-audit"))]
        { export_tiles::binding_counts() }
        #[cfg(feature = "resource-audit")]
        { [0; 3] }
    }
    pub fn thread_submits(&self) -> u64 { THREAD_SUBMITS.with(|n| n.get()) }
    pub fn thread_resident_progress(&self) -> Option<ResidentBatchProgress> { THREAD_RESIDENT_PROGRESS.with(|v| v.get()) }
    pub fn thread_resident_failure(&self) -> Option<ResidentBatchFailure> { THREAD_RESIDENT_FAILURE.with(|v| v.get()) }

    fn record_submit(&self) {
        self.submits.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        THREAD_SUBMITS.with(|n| n.set(n.get().saturating_add(1)));
    }

    fn acquire_dispatch(&self) -> std::sync::MutexGuard<'_, ()> {
        self.acquire_dispatch_while(|| true).expect("unconditional dispatch")
    }

    fn acquire_dispatch_while(&self, mut proceed: impl FnMut() -> bool)
        -> Option<std::sync::MutexGuard<'_, ()>> {
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(250);
        loop {
            if !self.is_healthy() { return None; }
            match self.execution.try_lock() {
                Ok(guard) => return Some(guard),
                Err(std::sync::TryLockError::Poisoned(_)) => {
                    self.healthy.store(false, std::sync::atomic::Ordering::Release);
                    return None;
                }
                Err(std::sync::TryLockError::WouldBlock) => {
                    if std::time::Instant::now() >= deadline { return None; }
                    std::thread::sleep(std::time::Duration::from_millis(2));
                    // Only poll callers while we own no dispatch guard.
                    if !proceed() { return None; }
                }
            }
        }
    }

    fn await_maps(&self, rx: &std::sync::mpsc::Receiver<Result<(), wgpu::BufferAsyncError>>, count: usize) {
        let _wait = failure_trace::Span::new(failure_trace::Step::Wait);
        THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
        let start = std::time::Instant::now();
        // Software Vulkan on a contended host may spend several seconds
        // compiling a cold pipeline. Production and Android always use 5 s.
        let timeout = 5;
        #[cfg(all(debug_assertions, not(target_os = "android")))]
        let timeout = std::env::var("FILMROOM_GPU_MAP_TIMEOUT_SECS").ok()
            .and_then(|s| s.parse::<u64>().ok()).filter(|n| (5..=120).contains(n)).unwrap_or(timeout);
        let deadline = start + std::time::Duration::from_secs(timeout);
        let mut metrics = MapWaitSnapshot { expected_maps: count, ..Default::default() };
        let mut completed = 0;
        while completed < count {
            // A device error need not prevent an already submitted map from
            // completing. Drain it under the original deadline. A successful
            // map still has to pass SubmittedWork::complete before publication.
            if self.completion_uncertain.load(std::sync::atomic::Ordering::Acquire) {
                panic!("GPU_COMPLETION_UNCERTAIN");
            }
            let poll_start = std::time::Instant::now();
            { let _span = failure_trace::Span::new(failure_trace::Step::Poll);
            self.device.poll(wgpu::Maintain::Poll); }
            metrics.poll_count += 1;
            metrics.max_poll_ms = metrics.max_poll_ms.max(poll_start.elapsed().as_secs_f64() * 1000.0);
            match rx.try_recv() {
                Ok(Ok(())) => { completed += 1; }
                Ok(Err(_)) | Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                    // An upload map may fail before submission. Only a real
                    // unconfirmed SubmittedWork can make quarantine sticky.
                    self.healthy.store(false, std::sync::atomic::Ordering::SeqCst);
                    failure_trace::fail(failure_trace::Kind::MapFailed);
                    panic!("GPU_MAP_FAILED");
                }
                Err(std::sync::mpsc::TryRecvError::Empty) => {
                    if std::time::Instant::now() >= deadline {
                        self.healthy.store(false, std::sync::atomic::Ordering::Release);
                        metrics.blur = THREAD_BLUR_CONTEXT.with(std::cell::Cell::get);
                        metrics.elapsed_ms = start.elapsed().as_secs_f64() * 1000.0;
                        metrics.completed_maps = completed;
                        THREAD_WAIT_SNAPSHOT.with(|v| v.set(Some(metrics)));
                        tracing::warn!(elapsed_ms=metrics.elapsed_ms, polls=metrics.poll_count,
                            max_poll_ms=metrics.max_poll_ms, max_sleep_ms=metrics.max_sleep_ms,
                            completed_maps=completed, expected_maps=count, blur=?metrics.blur, "gpu_map_timeout_snapshot");
                        failure_trace::fail(failure_trace::Kind::MapTimeout);
                        panic!("GPU_MAP_TIMEOUT");
                    }
                    let sleep_start = std::time::Instant::now();
                    match metrics.poll_count {
                        0..=6 => std::thread::yield_now(),
                        7..=20 => std::thread::sleep(std::time::Duration::from_micros(25)),
                        21..=60 => std::thread::sleep(std::time::Duration::from_micros(100)),
                        _ => std::thread::sleep(std::time::Duration::from_micros(250)),
                    }
                    metrics.max_sleep_ms = metrics.max_sleep_ms.max(sleep_start.elapsed().as_secs_f64() * 1000.0);
                }
            }
        }
        // A completed slow map is usable. Use its wall time only to adjust
        // later work grouping; it is never a reason to discard a frame.
        #[cfg(target_os="android")]
        self.batch_pressure.observe(start.elapsed());
    }

    // The public standalone trait returns an image, while resident paths
    // can return None to their own planner. Never start either CPU route on
    // an unconfirmed submission.
    fn fallback_cpu(&self) -> crate::cpu_backend::CpuBackend {
        assert!(!self.completion_uncertain(), "GPU_COMPLETION_UNCERTAIN");
        crate::cpu_backend::CpuBackend
    }

    fn check_blur_output(&self, values: &[f32]) {
        if !crate::finite_f32(values) {
            self.healthy.store(false,std::sync::atomic::Ordering::Release);
            // Infallible session callbacks cannot publish a corrupt or short frame.
            // The enclosing resident attempt discards all its candidates.
            panic!("GPU_NONFINITE_BLUR");
        }
    }

    fn admits_rgb(&self, image: &ImageBuf, point: bool) -> bool {
        let limits = self.device.limits();
        let pixels = u64::from(image.width) * u64::from(image.height);
        self.is_healthy() && pixels > 0 && pixels <= u64::from(u32::MAX) / 3
            && pixels * 3 == image.data.len() as u64
            && pixels * 12 <= self.max_storage_buffer_binding_size().min(limits.max_buffer_size)
            && if point {
                point_dispatch_groups(pixels, limits.max_compute_workgroups_per_dimension).is_some()
            } else {
                image.width.max(image.height).div_ceil(16) <= limits.max_compute_workgroups_per_dimension
            }
    }

    #[cfg(test)]
    fn dispatch_compute(&self, shader: &'static str, bindings: &[GpuBuffer], n: u32, out: usize) -> Vec<f32> {
        self.try_dispatch_compute(shader, bindings, n, out).expect("test dispatch must execute")
    }

    /// Generic GPU compute dispatch helper.
    ///
    /// `shader_source` must be a `'static str` (typically from `include_str!`) so
    /// the cache can key by pointer identity.
    fn try_dispatch_compute(
        &self,
        shader_source: &'static str,
        bindings: &[GpuBuffer],
        n_pixels: u32,
        output_idx: usize,
    ) -> Option<Vec<f32>> {
        self.dispatch_compute_locked(self.acquire_dispatch_while(||true)?, shader_source, bindings, n_pixels, output_idx, None)
    }

    fn dispatch_compute_locked(
        &self,
        _execution: std::sync::MutexGuard<'_, ()>,
        shader_source: &'static str,
        bindings: &[GpuBuffer],
        n_pixels: u32,
        output_idx: usize,
        preview_stage: Option<ResidentStage>,
    ) -> Option<Vec<f32>> {
        #[cfg(feature = "resource-audit")]
        let _owner_device = crate::resource_audit::resident_owners::DeviceScope::begin_backend(self.audit_device_id, &self.audit_pending_writes);
        if !self.is_healthy() || output_idx >= bindings.len() { return None; }
        let t_start = std::time::Instant::now();
        let limits = self.device.limits();
        let num_workgroups = point_dispatch_groups(u64::from(n_pixels), limits.max_compute_workgroups_per_dimension)?;
        for binding in bindings {
            let size = binding.data.len() as u64;
            let limit = match binding.binding_type {
                wgpu::BufferBindingType::Storage { .. } => self.max_storage_buffer_binding_size(),
                wgpu::BufferBindingType::Uniform => u64::from(limits.max_uniform_buffer_binding_size),
            };
            if size == 0 || size > limit.min(limits.max_buffer_size) { return None; }
        }
        let types: Vec<_> = bindings.iter().map(|b| b.binding_type).collect();
        let cached = self.cached_pipeline(shader_source, &types);
        let pipeline = &cached.pipeline;
        let bind_group_layout = &cached.layout;
        let t_compile = t_start.elapsed();

        #[cfg(feature = "resource-audit")]
        let mut owners = crate::resource_audit::observed_owners::DispatchOwners::begin(self.audit_device_id);

        // Create GPU buffers
        let gpu_buffers: Vec<AuditBuffer> = bindings
            .iter()
            .map(|b| {
                let buffer = self.device
                    .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                        label: Some("buffer"),
                        contents: &b.data,
                        usage: b.usage,
                    });
                #[cfg(feature = "resource-audit")]
                owners.buffer(buffer.size());
                buffer
            })
            .collect();

        let bind_entries: Vec<AuditBindGroupEntry> = gpu_buffers
            .iter()
            .enumerate()
            .map(|(i, buf)| AuditBindGroupEntry {
                binding: i as u32,
                resource: buf.as_entire_binding(),
            })
            .collect();

        let bind_group = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("compute_bind_group"),
            layout: &bind_group_layout,
            entries: &bind_entries,
        });

        #[cfg(feature = "resource-audit")]
        owners.bind_group();

        // Readback buffer
        let output_size = bindings[output_idx].data.len() as u64;
        let readback = self.device.census_create_buffer(&wgpu::BufferDescriptor {
            label: Some("readback"),
            size: output_size,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });

        #[cfg(feature = "resource-audit")]
        owners.buffer(readback.size());

        // Dispatch
        // num_workgroups was checked before allocating bindings.

        let mut encoder = self.device.audit_create_command_encoder(&Default::default());
        #[cfg(feature = "resource-audit")]
        owners.encoder();
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("compute_pass"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&pipeline);
            pass.set_bind_group(0, &bind_group, &[]);
            pass.dispatch_workgroups(num_workgroups, 1, 1);
        }
        encoder.copy_buffer_to_buffer(&gpu_buffers[output_idx], 0, &readback, 0, output_size);
        let command = encoder.finish();
        #[cfg(feature = "resource-audit")]
        { owners.command(); owners.submitting(); }
        let mut attempt = preview_stage.map(|stage| ResidentBatchAttempt {
            stage, start: std::time::Instant::now(), completed: false,
        });
        let mut submission = self.submit_tracked(command);

        // Read back
        let slice = readback.slice(..);
        let (tx, rx) = std::sync::mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |r| {
            let _ = tx.send(r);
        });
        self.await_maps(&rx, 1);
        submission.complete();
        if let Some(attempt) = &mut attempt {
            attempt.completed = true;
            Self::record_batch(attempt.stage, attempt.start.elapsed().as_secs_f64()*1000.);
        }
        #[cfg(feature = "resource-audit")]
        owners.completed();

        let data = slice.get_mapped_range();
        let result: Vec<f32> = bytemuck::cast_slice(&data).to_vec();
        drop(data);
        readback.unmap();
        let _t_total = t_start.elapsed();
        let _ = t_compile;
        self.is_healthy().then_some(result)
    }

    /// One physical PSF pass over a packed scalar plane. Caller supplies halo
    /// and crops the core; only true image edges may use shader boundaries.
    /// Budget is the remaining budget after caller-owned images/spools.
    pub fn physical_blur_axis(&self, data: &[f32], width: u32, height: u32,
        sigma: f32, horizontal: bool, budget_bytes: u64,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<Vec<f32>> {
        self.physical_blur_axis_with_context(data, width, height, sigma, horizontal,
            budget_bytes, checkpoint, None)
    }

    /// Context-bearing variant used by staged physical PSF exports. Unknown
    /// component/channel are represented by u32::MAX, never guessed from a batch.
    pub fn physical_blur_axis_with_context(&self, data: &[f32], width: u32, height: u32,
        sigma: f32, horizontal: bool, budget_bytes: u64,
        checkpoint: &mut dyn FnMut() -> bool, component_channel: Option<(u32, u32)>) -> Option<Vec<f32>> {
        if !checkpoint() || !self.is_healthy() { return None; }
        let pixels = u64::from(width).checked_mul(u64::from(height))?;
        if pixels == 0 || pixels != data.len() as u64 || data.iter().any(|v| !v.is_finite()) { return None; }
        if !sigma.is_finite() || sigma < 0.0 { return None; }
        let sigma = sigma.max(0.01);
        let radius = crate::back_reflection_fir_radius(sigma)?;
        let kernel_bytes = u64::from(radius).checked_mul(2)?.checked_add(1)?.checked_mul(4)?;
        // Input binding copy, CPU zero/output copies, GPU input/output/map,
        // mapped copy and returned vector, initialization upload staging,
        // plus four kernel copies and uniform/slack. Driver-internal memory
        // is not measured by this conservative application-owned estimate.
        let reserved = pixels.checked_mul(48)?.checked_add(kernel_bytes.checked_mul(4)?)?.checked_add(4096)?;
        if reserved > budget_bytes || pixels.checked_mul(4)? > self.max_storage_buffer_binding_size()
            || point_dispatch_groups(pixels, self.device.limits().max_compute_workgroups_per_dimension).is_none() { return None; }
        let kernel = physical_fir_kernel(sigma, radius);
        let params = [width, height, radius, u32::from(horizontal), u32::from(sigma < 3.0), 0, 0, 0];
        let zeros = vec![0u8; (pixels * 4) as usize];
        struct ContextGuard(Option<BlurWaitContext>);
        impl Drop for ContextGuard {
            fn drop(&mut self) { THREAD_BLUR_CONTEXT.with(|v| v.set(self.0)); }
        }
        let (component, channel) = component_channel.unwrap_or((u32::MAX, u32::MAX));
        let _context = ContextGuard(THREAD_BLUR_CONTEXT.with(|v| v.replace(Some(BlurWaitContext {
            component, channel, radius, width, height, horizontal: Some(horizontal),
        }))));
        failure_trace::reset();
        THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
        let mut attempt = ResidentBatchAttempt { stage: ResidentStage::Halation,
            start: std::time::Instant::now(), completed: false };
        let output = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/halation_axis.wgsl"),
            &[GpuBuffer::uniform(bytemuck::cast_slice(&params)),
              GpuBuffer::storage_ro(bytemuck::cast_slice(data)),
              GpuBuffer::storage_ro(bytemuck::cast_slice(&kernel)), GpuBuffer::storage_rw(&zeros)],
            pixels as u32, 3)?;
        attempt.completed = true;
        if !checkpoint() { return None; }
        Some(output)
    }

    // Each source has its own static pipeline key. Only a physical preview
    // inside the matching device's constants scope can use the split ABI.
    fn preview_axis_shader(&self) -> (&'static str, usize) {
        #[cfg(not(feature = "resource-audit"))]
        if export_tiles::preview_constants_active(&self.device) {
            return (include_str!("../../spektrafilm-shaders/wgsl/preview_halation_resident.wgsl"), 12);
        }
        (include_str!("../../spektrafilm-shaders/wgsl/preview_halation_axis.wgsl"), 8)
    }

    /// Limit the *input* to 512 K scalar samples and the retained outputs
    /// to 64 million FIR taps per dispatch. Both constraints are independent.
    pub fn preview_halation_axis_lines(span: u32, kept: u32, radius: u32) -> Option<u32> {
        if kept == 0 || kept > span { return None; }
        let input = (512 * 1024) / span;
        let taps = u64::from(kept).checked_mul(2 * u64::from(radius) + 1)?;
        let lines = input.min((64_000_000 / taps) as u32);
        (lines > 0).then_some(lines)
    }

    /// Both axes may share a submit only if their *combined* work fits a
    /// normal cancellation interval. Otherwise callers keep the strip path.
    pub fn preview_pair_fits([w,h]:[u32;2], [kw,kh]:[u32;2], r:u32) -> bool {
        !cfg!(feature="resource-audit") && kw>0 && kh>0 && kw<=w && kh<=h
            && u64::from(w)*u64::from(h)<=512*1024
            && u64::from(kw)*(u64::from(h)+u64::from(kh))*(2*u64::from(r)+1)<=64_000_000
    }

    /// Each axis can be split at any output sample without changing its
    /// reduction. Keep the same input limit and fence every 64 million taps.
    /// Larger work stays on the ordinary separately cropped strip route.
    pub fn preview_resident_pair_fits([w,h]:[u32;2], [kw,kh]:[u32;2], r:u32) -> bool {
        let pixels = u64::from(w) * u64::from(h);
        let taps = 2 * u64::from(r) + 1;
        !cfg!(feature = "resource-audit") && kw > 0 && kh > 0 && kw <= w && kh <= h
            && pixels <= 512*1024 && 48*pixels + 16*taps + 4096 <= 32<<20
            && taps <= 64_000_000
            && u64::from(kw) * (u64::from(h) + u64::from(kh)) <= 8 * (64_000_000 / taps)
    }

    // The audit build traces the two ordinary axis submissions separately.
    #[cfg(feature="resource-audit")]
    pub fn preview_physical_pair(&self, _data:&[f32], _extent:[u32;2], _crop:[u32;4],
        _sigma:f32, _checkpoint:&mut dyn FnMut()->bool, _context:[u32;2])->Option<Vec<f32>> { None }

    #[cfg(not(feature="resource-audit"))]
    /// Keep the horizontal intermediate on the device. Vertical reuses the
    /// original input buffer, overwriting only its already-consumed prefix.
    /// No staging write is queued before cancellation and all maps are drained.
    #[allow(clippy::too_many_arguments)]
    pub fn preview_physical_pair(&self, data:&[f32], [w,h]:[u32;2], [x,y,kw,kh]:[u32;4],
        sigma:f32, checkpoint:&mut dyn FnMut()->bool, [component,channel]:[u32;2])->Option<Vec<f32>> {
        use wgpu::BufferBindingType::{Storage,Uniform};
        use wgpu::BufferUsages as U;
        let r=crate::back_reflection_fir_radius(sigma)?;
        let (source,words)=self.preview_axis_shader();
        let resident=words==12;
        let fits=if resident {Self::preview_resident_pair_fits([w,h],[kw,kh],r)}
            else {Self::preview_pair_fits([w,h],[kw,kh],r)};
        if !fits || x.checked_add(kw)?>w || y.checked_add(kh)?>h
            || data.len()!=w as usize*h as usize || !self.is_healthy() || !checkpoint()
            || !crate::finite_f32(data) {return None;}
        let kernel_size=(2*u64::from(r)+1)*4;
        let pixels=u64::from(w)*u64::from(h);
        let binding=self.max_storage_buffer_binding_size().min(self.device.limits().max_buffer_size);
        let aligned_pixels=(pixels*4).next_multiple_of(wgpu::MAP_ALIGNMENT);
        if aligned_pixels.max(kernel_size)>binding || 48*pixels+4*kernel_size+4096>32<<20 {return None;}
        let limit=self.device.limits().max_compute_workgroups_per_dimension;
        point_dispatch_groups(u64::from(kw)*u64::from(h),limit)?;
        point_dispatch_groups(u64::from(kw)*u64::from(kh),limit)?;
        let weights=physical_fir_kernel(sigma.max(0.01),r);
        if !checkpoint() {return None;}
        let mut execution=self.acquire_dispatch_while(&mut *checkpoint)?;
        if !self.is_healthy() {return None;}
        let read=Storage{read_only:true};
        let layout=[Uniform,read,read,Storage{read_only:false}];
        let align_map=|n:u64| (n + wgpu::MAP_ALIGNMENT - 1) & !(wgpu::MAP_ALIGNMENT - 1);
        let mapped=self.mappable_primary_buffers();
        let data_bytes=u64::from(w)*u64::from(h)*4;
        let data_map=align_map(data_bytes);
        let a={
            let usage=U::STORAGE|U::COPY_SRC|if mapped {U::MAP_WRITE} else {U::COPY_DST};
            let desc=wgpu::BufferDescriptor {
                label:Some("preview_axis"), size:data_map, usage, mapped_at_creation:false,
            };
            #[cfg(not(feature = "resource-audit"))]
            let a=export_tiles::acquire(&self.device, TileSlot::Input, &desc);
            #[cfg(feature = "resource-audit")]
            let a=self.device.census_create_buffer(&desc);
            if mapped {
                let slice=a.slice(..data_map);
                let (tx,rx)=std::sync::mpsc::channel();
                slice.map_async(wgpu::MapMode::Write, move |r|{let _=tx.send(r);});
                self.await_maps(&rx,1);
                slice.get_mapped_range_mut()[..data_bytes as usize]
                    .copy_from_slice(bytemuck::cast_slice(data));
                a.unmap();
            } else {
                self.queue.census_write_buffer(&a, 0, bytemuck::cast_slice(data));
            }
            a
        };
        let extra=if resident {U::COPY_SRC} else {U::empty()};
        let b_desc=wgpu::BufferDescriptor {
            label:Some("preview_axis"), size:align_map(u64::from(kw*h)*4),
            usage:U::STORAGE|U::COPY_DST|extra|if mapped {U::MAP_READ} else {U::empty()},
            mapped_at_creation:false,
        };
        #[cfg(not(feature = "resource-audit"))]
        let b=export_tiles::acquire(&self.device, TileSlot::Output, &b_desc);
        #[cfg(feature = "resource-audit")]
        let b=self.device.census_create_buffer(&b_desc);
        let k=self.device.original_constant(resident,&wgpu::util::BufferInitDescriptor {
            label:Some("preview_blur_kernel"), contents:bytemuck::cast_slice(&weights), usage:U::STORAGE});
        let reflect=u32::from(sigma<3.);
        let size=u64::from(kw*kh)*4;
        let size_map=align_map(size);
        let staging=(!mapped).then(|| {
            let desc=wgpu::BufferDescriptor {
                label:Some("preview_axis"), size:size_map,
                usage:U::COPY_DST|U::MAP_READ, mapped_at_creation:false,
            };
            #[cfg(not(feature = "resource-audit"))]
            { export_tiles::acquire(&self.device, TileSlot::Temp0, &desc) }
            #[cfg(feature = "resource-audit")]
            { self.device.census_create_buffer(&desc) }
        });
        let target=staging.as_ref().unwrap_or(&b);
        let cap=if resident && kw%4==0 {((64_000_000/(2*r+1)) & !3).max(4)} else {64_000_000/(2*r+1)};
        let total=kw*(h+kh);
        let fence=(total>cap).then(|| {
            let desc=wgpu::BufferDescriptor {
                label:Some("preview_axis_fence"), size:4,
                usage:U::COPY_DST|U::MAP_READ, mapped_at_creation:false,
            };
            #[cfg(not(feature = "resource-audit"))]
            { export_tiles::acquire(&self.device, TileSlot::Completion, &desc) }
            #[cfg(feature = "resource-audit")]
            { self.device.census_create_buffer(&desc) }
        });
        struct Restore(Option<BlurWaitContext>);
        impl Drop for Restore {
            fn drop(&mut self){THREAD_BLUR_CONTEXT.with(|v|v.set(self.0));}
        }
        let _restore=Restore(THREAD_BLUR_CONTEXT.with(|v|v.replace(Some(BlurWaitContext {
            component,channel,radius:r,width:w,height:h,horizontal:None,
        }))));
        let mut done=0;
        while done<total {
            let mut encoder=self.device.audit_create_command_encoder(&Default::default());
            let end=total.min(done+cap);
            while done<end {
                let horizontal=done<kw*h;
                let count=if horizontal {end.min(kw*h)-done} else {end-done};
                let (p,src,dst)=if horizontal {
                    ([w,h,r,1,reflect,x,kw,h,done,count,0,0],&a,&b)
                } else {
                    ([kw,h,r,0,reflect,y,kw,kh,done-kw*h,count,0,0],&b,&a)
                };
                let vector=if resident {Self::physical_axis4(&p)} else {None};
                let pipeline=self.cached_pipeline(vector.unwrap_or(source),&layout);
                let params=self.device.original_constant(resident,&wgpu::util::BufferInitDescriptor {
                    label:Some("preview_axis_params"), contents:bytemuck::cast_slice(&p[..words]), usage:U::UNIFORM});
                let bg=self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label:Some("preview_axis_pair"),layout:&pipeline.layout,entries:&[
                        AuditBindGroupEntry{binding:0,resource:params.as_entire_binding()},
                        AuditBindGroupEntry{binding:1,resource:src.as_entire_binding()},
                        AuditBindGroupEntry{binding:2,resource:k.as_entire_binding()},
                        AuditBindGroupEntry{binding:3,resource:dst.as_entire_binding()},
                    ]});
                let mut pass=encoder.begin_compute_pass(&Default::default());
                pass.set_pipeline(&pipeline.pipeline);
                pass.set_bind_group(0,&bg,&[]);
                let lanes=if vector.is_some() {Self::export_axis4_lanes(&p)} else {count};
                pass.dispatch_workgroups(lanes.div_ceil(POINT_WORKGROUP_SIZE),1,1);
                done+=count;
            }
            let (completed,bytes)=if done==total {
                encoder.copy_buffer_to_buffer(&a,0,target,0,size);
                (target,size_map)
            } else {
                let f=fence.as_ref()?;
                encoder.copy_buffer_to_buffer(if done<=kw*h {&b} else {&a},0,f,0,4);
                (f,4)
            };
            failure_trace::reset();
            THREAD_WAIT_SNAPSHOT.with(|v|v.set(None));
            let mut attempt=ResidentBatchAttempt{stage:ResidentStage::Halation,
                start:std::time::Instant::now(),completed:false};
            let mut submission=self.submit_tracked(encoder.finish());
            let slice=completed.slice(..bytes);
            let (tx,rx)=std::sync::mpsc::channel();
            slice.map_async(wgpu::MapMode::Read,move |s|{let _=tx.send(s);});
            self.await_maps(&rx,1);
            submission.complete();
            attempt.completed=true;
            Self::record_batch(ResidentStage::Halation,attempt.start.elapsed().as_secs_f64()*1000.);
            if done==total {break;}
            completed.unmap();
            // No encoder is pending. Keep both planes exclusively owned by
            // this invocation while the slider may preempt at this fence.
            drop(submission);
            drop(execution);
            if !checkpoint() {return None;}
            execution=self.acquire_dispatch_while(&mut *checkpoint)?;
            if !self.is_healthy() {return None;}
        }
        let slice=target.slice(..size_map);
        drop(execution);
        let result:Vec<f32>=bytemuck::cast_slice(&slice.get_mapped_range()[..size as usize]).to_vec();
        target.unmap();
        #[cfg(not(feature = "resource-audit"))]
        {
            export_tiles::retire(&self.device, TileSlot::Input, &a);
            export_tiles::retire(&self.device, TileSlot::Output, &b);
            if let Some(s)=staging.as_ref() { export_tiles::retire(&self.device, TileSlot::Temp0, s); }
            if let Some(f)=fence.as_ref() { export_tiles::retire(&self.device, TileSlot::Completion, f); }
        }
        (checkpoint() && crate::finite_f32(&result)).then_some(result)
    }

    /// Storage-buffer sub-binding alignment in `f32` elements (at least 4 for `vec4<f32>`).
    pub fn storage_offset_align_f32(&self) -> u32 {
        (self.device.limits().min_storage_buffer_offset_alignment.max(16) / 4).max(4)
    }

    #[cfg(feature = "resource-audit")]
    pub fn preview_physical_block(
        &self,
        _packed_inputs: &[f32],
        _terms: &[crate::PreviewPhysicalTerm],
        _block: crate::PreviewPhysicalBlock,
        _checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<Vec<f32>> {
        None
    }

    /// Execute all physical back-reflection terms of a preview FilmLog block plus
    /// bilinear upsample, weighted accumulation, ScatteredRaw blend, renormalization,
    /// and exact GPU `log10` in 1-2 bounded submissions instead of 13 separate roundtrips.
    #[cfg(not(feature = "resource-audit"))]
    pub fn preview_physical_block(
        &self,
        packed_inputs: &[f32],
        terms: &[crate::PreviewPhysicalTerm],
        block: crate::PreviewPhysicalBlock,
        checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<Vec<f32>> {
        use wgpu::BufferBindingType::{Storage, Uniform};
        use wgpu::BufferUsages as U;

        if terms.is_empty() || terms.len() > 16 || !self.is_healthy() || !checkpoint() {
            return None;
        }
        let (source, words) = self.preview_axis_shader();
        if words != 12 {
            return None;
        }
        let [cell_x, cell_y, cell_w, cell_h] = block.cell;
        let cell_pixels = u64::from(cell_w).checked_mul(u64::from(cell_h))?;
        let raw_floats = cell_pixels.checked_mul(3)?;
        if cell_pixels == 0 || block.scale.iter().any(|s| !s.is_finite() || *s <= -1.0) {
            return None;
        }
        if let Some(planes) = block.raw_planes {
            for [off, sw, cx, cy] in planes {
                if cx.checked_add(cell_w)? > sw {
                    return None;
                }
                let last_row = u64::from(cy.checked_add(cell_h - 1)?);
                let end = u64::from(off)
                    .checked_add(last_row.checked_mul(u64::from(sw))?)?
                    .checked_add(u64::from(cx + cell_w))?;
                if end > packed_inputs.len() as u64 {
                    return None;
                }
            }
        } else if block.raw_offset_f32 == u32::MAX
            || u64::from(block.raw_offset_f32).checked_add(raw_floats)? > packed_inputs.len() as u64
        {
            return None;
        }

        let align_f32 = u64::from(self.storage_offset_align_f32());
        let align_bytes = align_f32 * 4;
        let align_map = |n: u64| (n + wgpu::MAP_ALIGNMENT - 1) & !(wgpu::MAP_ALIGNMENT - 1);
        let binding_limit = self
            .max_storage_buffer_binding_size()
            .min(self.device.limits().max_buffer_size);
        let wg_limit = self.device.limits().max_compute_workgroups_per_dimension;
        point_dispatch_groups(cell_pixels, wg_limit)?;

        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct GpuTermDesc {
            out_offset: u32,
            target_x: u32,
            target_y: u32,
            target_w: u32,
            grid_w: u32,
            grid_h: u32,
            d: u32,
            channel: u32,
            weight: f32,
            _pad0: u32,
            _pad1: u32,
            _pad2: u32,
        }
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct CombineParams {
            cell_x: u32,
            cell_y: u32,
            cell_w: u32,
            cell_h: u32,
            raw_offset: u32,
            n_terms: u32,
            normalize: u32,
            linear_output: u32,
            scale: [f32; 4],
            norm: [f32; 4],
            raw_planes: [[u32; 4]; 3],
        }

        struct PreparedTerm {
            term: crate::PreviewPhysicalTerm,
            radius: u32,
            in_offset_bytes: u64,
            in_bind_bytes: u64,
            out_offset_bytes: u64,
            out_bind_bytes: u64,
            weights: std::sync::Arc<[f32]>,
        }

        let sample_bounds = |start: u32, len: u32, grid: u32, d: u32| -> Option<(u32, u32)> {
            if grid == 0 || grid > (1 << 24) || len == 0 || d == 0 {
                return None;
            }
            let sample = |px: u32| -> (u32, u32) {
                let p = ((px as f32 + 0.5) / d as f32 - 0.5).clamp(0.0, (grid - 1) as f32);
                let i = (p as u32).min(grid - 1);
                (i, (i + 1).min(grid - 1))
            };
            let lo = sample(start).0;
            let hi = sample(start.checked_add(len - 1)?).1;
            (lo <= hi).then_some((lo, hi))
        };

        let mut prepared = Vec::with_capacity(terms.len());
        let mut gpu_descs = Vec::with_capacity(terms.len());
        let mut out_cursor_f32: u64 = 0;
        let mut max_mid_bytes: u64 = 0;
        let mut total_kernel_bytes: u64 = 0;
        let mut total_taps: u64 = 0;

        for &t in terms {
            let [w, h] = t.extent;
            let [cx, cy, kw, kh] = t.crop;
            let [tx, ty, tw, th] = t.target;
            let [gw, gh] = t.grid;
            if !t.sigma.is_finite()
                || t.sigma < 0.0
                || !t.weight.is_finite()
                || t.channel > 2
                || !matches!(t.d, 1 | 2 | 4)
                || gw == 0
                || gh == 0
                || gw > (1 << 24)
                || gh > (1 << 24)
                || kw != tw
                || kh != th
                || cx.checked_add(kw)? > w
                || cy.checked_add(kh)? > h
            {
                return None;
            }
            if t.d == 1 {
                if tx != cell_x || ty != cell_y || tw != cell_w || th != cell_h {
                    return None;
                }
            } else {
                let (x0, x1) = sample_bounds(cell_x, cell_w, gw, t.d)?;
                let (y0, y1) = sample_bounds(cell_y, cell_h, gh, t.d)?;
                if x0 < tx || x1 >= tx.checked_add(tw)? || y0 < ty || y1 >= ty.checked_add(th)? {
                    return None;
                }
            }
            let r = crate::back_reflection_fir_radius(t.sigma)?;
            if !Self::preview_resident_pair_fits([w, h], [kw, kh], r) {
                return None;
            }
            let in_floats = u64::from(w).checked_mul(u64::from(h))?;
            let in_padded_floats = in_floats.next_multiple_of(align_f32);
            if u64::from(t.in_offset_f32) % align_f32 != 0
                || u64::from(t.in_offset_f32).checked_add(in_padded_floats)? > packed_inputs.len() as u64
            {
                return None;
            }
            let mid_bytes = u64::from(kw).checked_mul(u64::from(h))?.checked_mul(4)?.next_multiple_of(16);
            let out_floats = u64::from(kw).checked_mul(u64::from(kh))?;
            let out_padded_floats = out_floats.next_multiple_of(align_f32);
            let out_offset_f32 = u32::try_from(out_cursor_f32).ok()?;
            let kernel_bytes = (2 * u64::from(r) + 1) * 4;
            if kernel_bytes > binding_limit {
                return None;
            }
            total_kernel_bytes = total_kernel_bytes.checked_add(align_map(kernel_bytes))?;
            point_dispatch_groups(u64::from(kw).checked_mul(u64::from(h))?, wg_limit)?;
            point_dispatch_groups(out_floats, wg_limit)?;

            let in_offset_bytes = u64::from(t.in_offset_f32) * 4;
            let in_bind_bytes = (in_floats * 4).next_multiple_of(16);
            let out_offset_bytes = out_cursor_f32 * 4;
            let out_bind_bytes = (out_floats * 4).next_multiple_of(16);
            out_cursor_f32 = out_cursor_f32.checked_add(out_padded_floats)?;
            max_mid_bytes = max_mid_bytes.max(mid_bytes);
            let taps_per_px = 2 * u64::from(r) + 1;
            total_taps = total_taps.saturating_add(
                u64::from(kw) * (u64::from(h) + u64::from(kh)) * taps_per_px,
            );

            let weights = physical_fir_kernel(t.sigma.max(0.01), r);
            gpu_descs.push(GpuTermDesc {
                out_offset: out_offset_f32,
                target_x: tx,
                target_y: ty,
                target_w: tw,
                grid_w: gw,
                grid_h: gh,
                d: t.d,
                channel: t.channel,
                weight: t.weight,
                _pad0: 0,
                _pad1: 0,
                _pad2: 0,
            });
            prepared.push(PreparedTerm {
                term: t,
                radius: r,
                in_offset_bytes,
                in_bind_bytes,
                out_offset_bytes,
                out_bind_bytes,
                weights,
            });
        }

        let mapped = self.mappable_primary_buffers();
        let in_bytes = (packed_inputs.len() as u64) * 4;
        let in_map = align_map(in_bytes.next_multiple_of(align_bytes));
        let out_bytes = out_cursor_f32.checked_mul(4)?;
        let out_map = align_map(out_bytes.next_multiple_of(align_bytes));
        let mid_size = align_map(max_mid_bytes.next_multiple_of(align_bytes));
        let final_bytes = raw_floats.checked_mul(4)?;
        let final_map = align_map(final_bytes);
        let staging_bytes = if mapped { 0 } else { final_map };
        // Stay strictly within the 32 MiB physical preview scratch envelope
        // (including non-mappable staging readback and per-term kernel buffers).
        let total_device_bytes = in_map
            .checked_add(out_map)?
            .checked_add(mid_size)?
            .checked_add(final_map)?
            .checked_add(staging_bytes)?
            .checked_add(total_kernel_bytes)?;
        if in_map > binding_limit
            || out_map > binding_limit
            || mid_size > binding_limit
            || final_map > binding_limit
            || total_device_bytes > 28 << 20
        {
            return None;
        }
        if !crate::finite_f32(packed_inputs) || !checkpoint() {
            return None;
        }

        let execution = self.acquire_dispatch_while(&mut *checkpoint)?;
        if !self.is_healthy() {
            return None;
        }

        let read = Storage { read_only: true };
        let rw = Storage { read_only: false };
        let blur_layout = [Uniform, read, read, rw];
        let uniforms = export_tiles::begin_uniforms(&self.device);
        let desc_bytes = std::mem::size_of_val(gpu_descs.as_slice()) as u64;
        export_tiles::trim_physical(&self.device,
            [in_map, out_map, final_map, mid_size, staging_bytes, 4, desc_bytes, 0, 0],
            (28 << 20) - total_device_bytes);

        let in_buf = {
            let usage = U::STORAGE | U::COPY_SRC | U::COPY_DST | if mapped { U::MAP_WRITE } else { U::empty() };
            let desc = wgpu::BufferDescriptor {
                label: Some("preview_axis"),
                size: in_map,
                usage,
                mapped_at_creation: false,
            };
            let buf = export_tiles::acquire(&self.device, TileSlot::Input, &desc);
            if mapped {
                let slice = buf.slice(..in_map);
                let (tx, rx) = std::sync::mpsc::channel();
                slice.map_async(wgpu::MapMode::Write, move |r| { let _ = tx.send(r); });
                self.await_maps(&rx, 1);
                slice.get_mapped_range_mut()[..in_bytes as usize]
                    .copy_from_slice(bytemuck::cast_slice(packed_inputs));
                buf.unmap();
            } else {
                self.queue.census_write_buffer(&buf, 0, bytemuck::cast_slice(packed_inputs));
            }
            buf
        };
        let out_buf = export_tiles::acquire(
            &self.device,
            TileSlot::Output,
            &wgpu::BufferDescriptor {
                label: Some("preview_axis"),
                size: out_map,
                usage: U::STORAGE | U::COPY_DST | U::COPY_SRC | if mapped { U::MAP_READ } else { U::empty() },
                mapped_at_creation: false,
            },
        );
        let mid_buf = export_tiles::acquire(
            &self.device,
            TileSlot::Temp1,
            &wgpu::BufferDescriptor {
                label: Some("preview_axis_mid"),
                size: mid_size,
                usage: U::STORAGE | U::COPY_SRC | U::COPY_DST,
                mapped_at_creation: false,
            },
        );
        let final_buf = export_tiles::acquire(
            &self.device,
            TileSlot::Temp0,
            &wgpu::BufferDescriptor {
                label: Some("preview_axis_final"),
                size: final_map,
                usage: U::STORAGE | U::COPY_SRC | if mapped { U::MAP_READ } else { U::empty() },
                mapped_at_creation: false,
            },
        );
        let staging = (!mapped).then(|| {
            export_tiles::acquire(
                &self.device,
                TileSlot::Temp2,
                &wgpu::BufferDescriptor {
                    label: Some("preview_axis_staging"),
                    size: final_map,
                    usage: U::COPY_DST | U::MAP_READ,
                    mapped_at_creation: false,
                },
            )
        });
        // Freeze this budget across both axes so every split has an allocated fence.
        let batch_tap_limit = self.batch_pressure.limit(256_000_000);
        let fence = (total_taps > batch_tap_limit).then(|| {
            export_tiles::acquire(
                &self.device,
                TileSlot::Completion,
                &wgpu::BufferDescriptor {
                    label: Some("preview_axis_fence"),
                    size: 4,
                    usage: U::COPY_DST | U::MAP_READ,
                    mapped_at_creation: false,
                },
            )
        });

        struct Restore(Option<BlurWaitContext>);
        impl Drop for Restore {
            fn drop(&mut self) {
                THREAD_BLUR_CONTEXT.with(|v| v.set(self.0));
            }
        }
        let _restore = Restore(THREAD_BLUR_CONTEXT.with(|v| {
            v.replace(Some(BlurWaitContext {
                component: 0,
                channel: 0,
                radius: prepared.iter().map(|p| p.radius).max().unwrap_or(0),
                width: cell_w,
                height: cell_h,
                horizontal: None,
            }))
        }));

        let mut encoder = self.device.audit_create_command_encoder(&Default::default());
        let mut batch_taps: u64 = 0;

        let mut exec_guard = Some(execution);
        let mut flush_fence = |encoder: &mut AuditCommandEncoder,
                               signal_src: &AuditBuffer,
                               checkpoint: &mut dyn FnMut() -> bool|
         -> Option<()> {
            let f = fence.as_ref()?;
            encoder.copy_buffer_to_buffer(signal_src, 0, f, 0, 4);
            let finished = std::mem::replace(
                encoder,
                self.device.audit_create_command_encoder(&Default::default()),
            );
            failure_trace::reset();
            THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
            let mut attempt = ResidentBatchAttempt {
                stage: ResidentStage::Halation,
                start: std::time::Instant::now(),
                completed: false,
            };
            let mut submission = self.submit_tracked(finished.finish());
            let slice = f.slice(..4);
            let (tx, rx) = std::sync::mpsc::channel();
            slice.map_async(wgpu::MapMode::Read, move |s| { let _ = tx.send(s); });
            self.await_maps(&rx, 1);
            submission.complete();
            attempt.completed = true;
            Self::record_batch(ResidentStage::Halation, attempt.start.elapsed().as_secs_f64() * 1000.);
            f.unmap();
            drop(submission);
            drop(exec_guard.take());
            if !checkpoint() {
                return None;
            }
            exec_guard = Some(self.acquire_dispatch_while(&mut *checkpoint)?);
            if !self.is_healthy() {
                return None;
            }
            Some(())
        };
        let mut last_written: &AuditBuffer = &mid_buf;
        for pt in &prepared {
            let t = pt.term;
            let [w, h] = t.extent;
            let [cx, cy, kw, kh] = t.crop;
            let r = pt.radius;
            let reflect = u32::from(t.sigma < 3.0);
            let taps_per_px = 2 * u64::from(r) + 1;
            let k_buf = self.device.original_constant(
                true,
                &wgpu::util::BufferInitDescriptor {
                    label: Some("preview_blur_kernel"),
                    contents: bytemuck::cast_slice(&pt.weights),
                    usage: U::STORAGE,
                },
            );
            let cap = if kw % 4 == 0 {
                ((batch_tap_limit / taps_per_px) as u32 & !3).max(4)
            } else {
                ((batch_tap_limit / taps_per_px) as u32).max(1)
            };

            // Horizontal pass(es): in_buf[in_offset..] -> mid_buf[0..]
            let h_total = kw * h;
            let mut h_done = 0u32;
            while h_done < h_total {
                let count = (h_total - h_done).min(cap);
                let avail_taps = batch_tap_limit.saturating_sub(batch_taps);
                if batch_taps > 0 && u64::from(count) * taps_per_px > avail_taps {
                    flush_fence(&mut encoder, last_written, checkpoint)?;
                    batch_taps = 0;
                }
                let p = [w, h, r, 1, reflect, cx, kw, h, h_done, count, 0, 0];
                let vector = Self::physical_axis4(&p);
                let pipeline = self.cached_pipeline(vector.unwrap_or(source), &blur_layout);
                let params = self.device.tile_uniform(
                    &self.queue, "preview_axis_params", bytemuck::cast_slice(&p));
                let mid_bind_bytes = (u64::from(kw) * u64::from(h) * 4).next_multiple_of(16);
                let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some("preview_block_h"),
                    layout: &pipeline.layout,
                    entries: &[
                        AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                        AuditBindGroupEntry {
                            binding: 1,
                            resource: wgpu::BindingResource::Buffer(wgpu::BufferBinding {
                                buffer: &in_buf,
                                offset: pt.in_offset_bytes,
                                size: wgpu::BufferSize::new(pt.in_bind_bytes),
                            }),
                        },
                        AuditBindGroupEntry { binding: 2, resource: k_buf.as_entire_binding() },
                        AuditBindGroupEntry {
                            binding: 3,
                            resource: wgpu::BindingResource::Buffer(wgpu::BufferBinding {
                                buffer: &mid_buf,
                                offset: 0,
                                size: wgpu::BufferSize::new(mid_bind_bytes),
                            }),
                        },
                    ],
                });
                {
                    let mut pass = encoder.begin_compute_pass(&Default::default());
                    pass.set_pipeline(&pipeline.pipeline);
                    pass.set_bind_group(0, &bg, &[]);
                    let lanes = if vector.is_some() { Self::export_axis4_lanes(&p) } else { count };
                    pass.dispatch_workgroups(lanes.div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
                }
                last_written = &mid_buf;
                h_done += count;
                batch_taps = batch_taps.saturating_add(u64::from(count) * taps_per_px);
            }

            // Vertical pass(es): mid_buf[0..] -> out_buf[out_offset..]
            let v_total = kw * kh;
            let mut v_done = 0u32;
            while v_done < v_total {
                let count = (v_total - v_done).min(cap);
                let avail_taps = batch_tap_limit.saturating_sub(batch_taps);
                if batch_taps > 0 && u64::from(count) * taps_per_px > avail_taps {
                    flush_fence(&mut encoder, last_written, checkpoint)?;
                    batch_taps = 0;
                }
                let p = [kw, h, r, 0, reflect, cy, kw, kh, v_done, count, 0, 0];
                let vector = Self::physical_axis4(&p);
                let pipeline = self.cached_pipeline(vector.unwrap_or(source), &blur_layout);
                let params = self.device.tile_uniform(
                    &self.queue, "preview_axis_params", bytemuck::cast_slice(&p));
                let mid_bind_bytes = (u64::from(kw) * u64::from(h) * 4).next_multiple_of(16);
                let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some("preview_block_v"),
                    layout: &pipeline.layout,
                    entries: &[
                        AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                        AuditBindGroupEntry {
                            binding: 1,
                            resource: wgpu::BindingResource::Buffer(wgpu::BufferBinding {
                                buffer: &mid_buf,
                                offset: 0,
                                size: wgpu::BufferSize::new(mid_bind_bytes),
                            }),
                        },
                        AuditBindGroupEntry { binding: 2, resource: k_buf.as_entire_binding() },
                        AuditBindGroupEntry {
                            binding: 3,
                            resource: wgpu::BindingResource::Buffer(wgpu::BufferBinding {
                                buffer: &out_buf,
                                offset: pt.out_offset_bytes,
                                size: wgpu::BufferSize::new(pt.out_bind_bytes),
                            }),
                        },
                    ],
                });
                {
                    let mut pass = encoder.begin_compute_pass(&Default::default());
                    pass.set_pipeline(&pipeline.pipeline);
                    pass.set_bind_group(0, &bg, &[]);
                    let lanes = if vector.is_some() { Self::export_axis4_lanes(&p) } else { count };
                    pass.dispatch_workgroups(lanes.div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
                }
                last_written = &out_buf;
                v_done += count;
                batch_taps = batch_taps.saturating_add(u64::from(count) * taps_per_px);
            }
        }
        drop(flush_fence);

        // Fused combine + bilinear upsample + ScatteredRaw blend + log10 pass
        let combine_pipe = self.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/preview_physical_combine.wgsl"),
            &[Uniform, read, read, read, rw],
        );
        let norm = block.scale.map(|s| 1.0 / (1.0 + s));
        let (raw_offset, raw_planes) = match block.raw_planes {
            Some(planes) => (u32::MAX, planes),
            None => (block.raw_offset_f32, [[0u32; 4]; 3]),
        };
        let combine_params = CombineParams {
            cell_x,
            cell_y,
            cell_w,
            cell_h,
            raw_offset,
            n_terms: gpu_descs.len() as u32,
            normalize: u32::from(block.normalize),
            linear_output: u32::from(block.linear_output),
            scale: [block.scale[0], block.scale[1], block.scale[2], 0.0],
            norm: [norm[0], norm[1], norm[2], 0.0],
            raw_planes,
        };
        let cp_buf = self.device.original_constant(
            true,
            &wgpu::util::BufferInitDescriptor {
                label: Some("preview_physical_combine_params"),
                contents: bytemuck::bytes_of(&combine_params),
                usage: U::UNIFORM,
            },
        );
        let descs_bytes: &[u8] = bytemuck::cast_slice(&gpu_descs);
        let descs_buf = export_tiles::acquire(
            &self.device,
            TileSlot::Aux0,
            &wgpu::BufferDescriptor {
                label: Some("preview_physical_combine_descs"),
                size: (descs_bytes.len() as u64).next_multiple_of(16),
                usage: U::STORAGE | U::COPY_DST,
                mapped_at_creation: false,
            },
        );
        self.queue.census_write_buffer(&descs_buf, 0, descs_bytes);
        let combine_bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("preview_physical_combine_bg"),
            layout: &combine_pipe.layout,
            entries: &[
                AuditBindGroupEntry { binding: 0, resource: cp_buf.as_entire_binding() },
                AuditBindGroupEntry { binding: 1, resource: in_buf.as_entire_binding() },
                AuditBindGroupEntry { binding: 2, resource: out_buf.as_entire_binding() },
                AuditBindGroupEntry { binding: 3, resource: descs_buf.as_entire_binding() },
                AuditBindGroupEntry { binding: 4, resource: final_buf.as_entire_binding() },
            ],
        });
        {
            let mut pass = encoder.begin_compute_pass(&Default::default());
            pass.set_pipeline(&combine_pipe.pipeline);
            pass.set_bind_group(0, &combine_bg, &[]);
            pass.dispatch_workgroups((cell_pixels as u32).div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
        }

        let target = if let Some(s) = staging.as_ref() {
            encoder.copy_buffer_to_buffer(&final_buf, 0, s, 0, final_bytes);
            s
        } else {
            &final_buf
        };

        failure_trace::reset();
        THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
        let mut attempt = ResidentBatchAttempt {
            stage: ResidentStage::Halation,
            start: std::time::Instant::now(),
            completed: false,
        };
        let mut submission = self.submit_tracked(encoder.finish());
        let slice = target.slice(..final_map);
        let (tx, rx) = std::sync::mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |s| { let _ = tx.send(s); });
        self.await_maps(&rx, 1);
        submission.complete();
        attempt.completed = true;
        Self::record_batch(ResidentStage::Halation, attempt.start.elapsed().as_secs_f64() * 1000.);

        drop(submission);
        drop(exec_guard);
        let result: Vec<f32> = bytemuck::cast_slice(&slice.get_mapped_range()[..final_bytes as usize]).to_vec();
        target.unmap();
        uniforms.complete();
        let ok = checkpoint() && crate::finite_f32(&result);
        if ok {
            export_tiles::retire(&self.device, TileSlot::Input, &in_buf);
            export_tiles::retire(&self.device, TileSlot::Output, &out_buf);
            export_tiles::retire(&self.device, TileSlot::Temp0, &final_buf);
            export_tiles::retire(&self.device, TileSlot::Temp1, &mid_buf);
            export_tiles::retire(&self.device, TileSlot::Aux0, &descs_buf);
            if let Some(s) = staging.as_ref() {
                export_tiles::retire(&self.device, TileSlot::Temp2, s);
            }
            if let Some(f) = fence.as_ref() {
                export_tiles::retire(&self.device, TileSlot::Completion, f);
            }
        }
        ok.then_some(result)
    }

    // Both vector kernels require full rows, a clamp kernel and aligned
    // output ranges. Small jobs retain scalar occupancy. The horizontal
    // specialization never sees an offset or a cropped last column.
    #[cfg(all(test, not(feature = "resource-audit")))]
    fn export_axis4(p: &[u32; 12]) -> Option<&'static str> {
        if p[4]!=0 || p[2]<12 || p[0]!=p[6] || p[0]%4!=0
            || p[8]%4!=0 || p[9]%4!=0 || p[9]<32768 {return None;}
        match p[3] {
            0 => Some(include_str!("../../spektrafilm-shaders/wgsl/export_halation_vertical4.wgsl")),
            1 if p[5]==0 && p[1]==p[7] && p[0]>=32 =>
                Some(include_str!("../../spektrafilm-shaders/wgsl/export_halation_horizontal4.wgsl")),
            _ => None,
        }
    }

    // Generalized vector admission for cropped horizontal preview windows
    // and medium-radius clamp FIR passes. Vertical requires width == out_width.
    #[cfg(not(feature = "resource-audit"))]
    fn physical_axis4(p: &[u32; 12]) -> Option<&'static str> {
        if p[4]!=0 || p[2]<4 || p[6]==0 || p[6]%4!=0
            || p[8]%4!=0 || p[9]%4!=0 || p[9]<4096 {return None;}
        match p[3] {
            0 if p[0]==p[6] => Some(include_str!("../../spektrafilm-shaders/wgsl/export_halation_vertical4.wgsl")),
            1 if p[1]==p[7] && p[6]>=16 =>
                Some(include_str!("../../spektrafilm-shaders/wgsl/export_halation_horizontal4.wgsl")),
            _ => None,
        }
    }

    #[cfg(not(feature = "resource-audit"))]
    fn export_axis4_lanes(p: &[u32; 12]) -> u32 {
        if p[3] == 0 {
            let stride = p[0] >> 2;
            let first_vec = p[8] >> 2;
            let count_vec = p[9] >> 2;
            let first_row = first_vec / stride;
            let last_row = (first_vec + count_vec - 1) / stride;
            let row_groups = (last_row - first_row + 1).div_ceil(4);
            row_groups * stride
        } else {
            p[9] >> 2
        }
    }

    /// A wide component that cannot keep both axes resident still has one
    /// complete, compact output per strip. Upload borrowed samples directly
    /// and reuse only immutable constants. The output is written in full.
    #[cfg(not(feature = "resource-audit"))]
    fn preview_axis_strip(&self, source: &'static str, data: &[f32], kernel: &[f32],
        params: &[u32; 12], checkpoint: &mut dyn FnMut() -> bool, export: bool) -> Option<Vec<f32>> {
        use wgpu::BufferBindingType::{Storage, Uniform};
        use wgpu::BufferUsages as U;
        let count = params[9];
        let packed = Self::physical_axis4(params);
        let vector = packed.is_some();
        let source = packed.unwrap_or(source);
        let align_map = |n: u64| (n + wgpu::MAP_ALIGNMENT - 1) & !(wgpu::MAP_ALIGNMENT - 1);
        let bytes = u64::from(count) * 4;
        let out_map = align_map(bytes);
        let in_bytes = data.len() as u64 * 4;
        let in_map = align_map(in_bytes);
        let execution = self.acquire_dispatch_while(&mut *checkpoint)?;
        if !self.is_healthy() { return None; }
        let setup = export.then(std::time::Instant::now);
        let read = Storage { read_only: true };
        let pipeline = self.cached_pipeline(source, &[Uniform, read, read, Storage { read_only: false }]);
        let direct = self.mappable_primary_buffers();
        export_tiles::trim_physical(&self.device,
            [in_map, out_map, if direct { 0 } else { out_map }, 0, 0, 0, 0, 0, 0], 0);
        let upload = export.then(std::time::Instant::now);
        let input = {
            let desc = wgpu::BufferDescriptor {
                label: Some("preview_axis_strip_input"), size: in_map,
                usage: U::STORAGE | U::COPY_SRC | if direct { U::MAP_WRITE } else { U::COPY_DST },
                mapped_at_creation: false,
            };
            let buf = export_tiles::acquire(&self.device, TileSlot::Input, &desc);
            if direct {
                let slice = buf.slice(..in_map);
                let (tx, rx) = std::sync::mpsc::channel();
                slice.map_async(wgpu::MapMode::Write, move |r| { let _ = tx.send(r); });
                self.await_maps(&rx, 1);
                slice.get_mapped_range_mut()[..in_bytes as usize]
                    .copy_from_slice(bytemuck::cast_slice(data));
                buf.unmap();
            } else {
                self.queue.census_write_buffer(&buf, 0, bytemuck::cast_slice(data));
            }
            buf
        };
        let upload_ms = upload.map(|t|t.elapsed().as_secs_f64()*1000.);
        let weights = self.device.tile_constant(&wgpu::util::BufferInitDescriptor {
            label: Some("preview_blur_kernel"), contents: bytemuck::cast_slice(kernel),
            usage: U::STORAGE,
        });
        let uniforms = export_tiles::begin_uniforms(&self.device);
        let uniform = self.device.tile_uniform(&self.queue, "preview_axis_params", bytemuck::cast_slice(params));
        let output = export_tiles::acquire(&self.device, TileSlot::Output, &wgpu::BufferDescriptor {
            label: Some("preview_axis_strip_output"), size: out_map,
            usage: U::STORAGE | U::COPY_DST | U::COPY_SRC | if direct { U::MAP_READ } else { U::empty() },
            mapped_at_creation: false,
        });
        let staging = (!direct).then(|| export_tiles::acquire(&self.device, TileSlot::Temp0, &wgpu::BufferDescriptor {
            label: Some("preview_axis_strip_staging"), size: out_map,
            usage: U::COPY_DST | U::MAP_READ, mapped_at_creation: false,
        }));
        let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("preview_axis_strip"), layout: &pipeline.layout, entries: &[
                AuditBindGroupEntry { binding: 0, resource: uniform.as_entire_binding() },
                AuditBindGroupEntry { binding: 1, resource: input.as_entire_binding() },
                AuditBindGroupEntry { binding: 2, resource: weights.as_entire_binding() },
                AuditBindGroupEntry { binding: 3, resource: output.as_entire_binding() },
            ],
        });
        let mut encoder = self.device.audit_create_command_encoder(&Default::default());
        {
            let mut pass = encoder.begin_compute_pass(&Default::default());
            pass.set_pipeline(&pipeline.pipeline);
            pass.set_bind_group(0, &bg, &[]);
            let lanes = if vector {Self::export_axis4_lanes(params)} else {count};
            pass.dispatch_workgroups(lanes.div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
        }
        if let Some(target) = &staging {
            encoder.copy_buffer_to_buffer(&output, 0, target, 0, bytes);
        }
        let setup_ms = setup.map(|t|t.elapsed().as_secs_f64()*1000.);
        let mut attempt = ResidentBatchAttempt { stage: ResidentStage::Halation,
            start: std::time::Instant::now(), completed: false };
        let mut submission = self.submit_tracked(encoder.finish());
        let readback = staging.as_ref().unwrap_or(&output);
        let slice = readback.slice(..out_map);
        let (tx, rx) = std::sync::mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |status| { let _ = tx.send(status); });
        self.await_maps(&rx, 1);
        submission.complete();
        attempt.completed = true;
        Self::record_batch(attempt.stage, attempt.start.elapsed().as_secs_f64()*1000.);
        // The private, completed map is not in the shared scratch pool.
        drop(execution);
        let readback_start = export.then(std::time::Instant::now);
        let result = bytemuck::cast_slice::<u8, f32>(&slice.get_mapped_range()[..bytes as usize]).to_vec();
        readback.unmap();
        uniforms.complete();
        export_tiles::retire(&self.device, TileSlot::Input, &input);
        export_tiles::retire(&self.device, TileSlot::Output, &output);
        if let Some(target) = staging.as_ref() {
            export_tiles::retire(&self.device, TileSlot::Temp0, target);
        }
        if let (Some(setup),Some(upload),Some(at))=(setup_ms,upload_ms,readback_start) {
            Self::record_transfer(setup,upload,at);
        }
        (checkpoint() && crate::finite_f32(&result)).then_some(result)
    }

    /// Windowed preview only. The complete input including the true PSF
    /// support is supplied, and [start, length] selects output coordinates
    /// on the filtered axis. Unfiltered coordinates remain unchanged.
    #[allow(clippy::too_many_arguments)]
    pub fn preview_physical_blur_axis(&self, data: &[f32], width: u32, height: u32,
        sigma: f32, horizontal: bool, [start, len]: [u32; 2], budget_bytes: u64,
        checkpoint: &mut dyn FnMut() -> bool, component_channel: Option<(u32, u32)>) -> Option<Vec<f32>> {
        self.cropped_physical_blur_axis(data, width, height, sigma, horizontal, [start, len],
            budget_bytes.min(32 << 20), checkpoint, component_channel, false, None)
    }

    /// The full-resolution export owns its own band allowance. Only the
    /// input footprint may grow; keep the bounded 256M-tap cancellation cap.
    #[allow(clippy::too_many_arguments)]
    pub fn export_physical_blur_axis(&self, data: &[f32], width: u32, height: u32,
        sigma: f32, horizontal: bool, window: [u32; 2], pair: Option<[u32;2]>, budget_bytes: u64,
        checkpoint: &mut dyn FnMut() -> bool, component_channel: (u32, u32)) -> Option<Vec<f32>> {
        self.cropped_physical_blur_axis(data, width, height, sigma, horizontal, window,
            budget_bytes.min(64 << 20), checkpoint, Some(component_channel), true, pair)
    }

    #[allow(clippy::too_many_arguments)]
    fn cropped_physical_blur_axis(&self, data: &[f32], width: u32, height: u32,
        sigma: f32, horizontal: bool, [start, len]: [u32; 2], budget_bytes: u64,
        checkpoint: &mut dyn FnMut() -> bool, component_channel: Option<(u32, u32)>,
        export: bool, pair: Option<[u32;2]>) -> Option<Vec<f32>> {
        if !checkpoint() || !self.is_healthy() || !sigma.is_finite() || sigma < 0.0 { return None; }
        let sigma = sigma.max(0.01);
        let radius = crate::back_reflection_fir_radius(sigma)?;
        let (span, lines) = if horizontal { (width, height) } else { (height, width) };
        let pixels = u64::from(width) * u64::from(height);
        if lines == 0 || len == 0 || start.checked_add(len)? > span { return None; }
        if export {
            let mut work=u64::from(len)*u64::from(lines);
            if let Some([head,tail])=pair {
                if horizontal || head>height || tail>height || pixels>1024*1024 { return None; }
                work+=u64::from(height-head)*u64::from(width);
                if (4*u64::from(len+tail)*u64::from(width)).next_multiple_of(wgpu::MAP_ALIGNMENT)>self.device.limits().max_buffer_size { return None; }
            }
            let cap = 256_000_000 / (2 * u64::from(radius) + 1);
            let limit = if pair.is_some() { 8 * (cap & !3) } else { cap };
            if pixels > 1024 * 1024 || work > limit {
                return None;
            }
        } else if lines > Self::preview_halation_axis_lines(span, len, radius)? { return None; }
        let kernel_bytes = (2 * u64::from(radius) + 1) * 4;
        // Prepay the same full-width copies and kernel scratch as export,
        // even though the actual output, map and readback are compact.
        let reserved = 48 * pixels + kernel_bytes * 4 + 4096;
        let (ow, oh) = if horizontal { (len, height) } else { (width, len) };
        let count = ow * oh;
        let aligned_pixels = (pixels * 4).next_multiple_of(wgpu::MAP_ALIGNMENT);
        if pixels != data.len() as u64 || reserved > budget_bytes
            || aligned_pixels.max(kernel_bytes) > self.max_storage_buffer_binding_size().min(self.device.limits().max_buffer_size)
            || point_dispatch_groups(u64::from(count), self.device.limits().max_compute_workgroups_per_dimension).is_none()
            || !crate::finite_f32(data) { return None; }
        let kernel = physical_fir_kernel(sigma, radius);
        let params = [width, height, radius, u32::from(horizontal), u32::from(sigma < 3.0), start, ow, oh, 0, count, 0, 0];
        if !checkpoint() { return None; }
        struct ContextGuard(Option<BlurWaitContext>);
        impl Drop for ContextGuard {
            fn drop(&mut self) { THREAD_BLUR_CONTEXT.with(|v| v.set(self.0)); }
        }
        let (component, channel) = component_channel.unwrap_or((u32::MAX, u32::MAX));
        let _context = ContextGuard(THREAD_BLUR_CONTEXT.with(|v| v.replace(Some(BlurWaitContext {
            component, channel, radius, width, height, horizontal: pair.is_none().then_some(horizontal),
        }))));
        failure_trace::reset();
        THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
        if let Some(rows)=pair {
            #[cfg(feature="resource-audit")]
            { let _=rows; return None; }
            #[cfg(not(feature="resource-audit"))]
            return self.export_axis_pair(data,&kernel,params,rows,checkpoint);
        }
        let (source, words) = self.preview_axis_shader();
        #[cfg(not(feature = "resource-audit"))]
        if words == 12 {
            return self.preview_axis_strip(source, data, &kernel, &params, checkpoint, export);
        }
        let zeros = vec![0u8; count as usize * 4];
        let output = self.dispatch_compute_locked(
            self.acquire_dispatch_while(&mut *checkpoint)?,
            source,
            &[GpuBuffer::uniform(bytemuck::cast_slice(&params[..words])),
              GpuBuffer::storage_ro(bytemuck::cast_slice(data)),
              GpuBuffer::storage_ro(bytemuck::cast_slice(&kernel)), GpuBuffer::storage_rw(&zeros)],
            count, 3, Some(ResidentStage::Halation))?;
        if !checkpoint() || output.len() != count as usize || !crate::finite_f32(&output) { return None; }
        Some(output)
    }

    /// A pair uploads each strip once. The completed H plane stays on the
    /// device across bounded dispatches until the last vertical output.
    /// Only the V window and the still-live H suffix cross back to the host.
    #[cfg(not(feature="resource-audit"))]
    fn export_axis_pair(&self, data:&[f32], kernel:&[f32], params:[u32;12], [head,tail]:[u32;2],
        checkpoint:&mut dyn FnMut()->bool)->Option<Vec<f32>> {
        use wgpu::BufferBindingType::{Storage,Uniform};
        use wgpu::BufferUsages as U;
        let source=include_str!("../../spektrafilm-shaders/wgsl/preview_halation_resident.wgsl");
        let [w,h,r,_,reflect,_,_,kept,_,_,_,_]=params;
        let fresh=(h-head)*w;
        let total=fresh+kept*w;
        // Keep the split aligned for both four-column kernels.
        let cap=(256_000_000/(2*r+1)) & !3;
        if fresh>0 {point_dispatch_groups(u64::from(fresh),self.device.limits().max_compute_workgroups_per_dimension)?;}
        let mut execution=self.acquire_dispatch_while(&mut *checkpoint)?;
        if !self.is_healthy() {return None;}
        let mut setup=std::time::Instant::now();
        let mut setup_ms=0.;
        let read=Storage{read_only:true};
        let layout=[Uniform,read,read,Storage{read_only:false}];
        let align_map=|n:u64| (n + wgpu::MAP_ALIGNMENT - 1) & !(wgpu::MAP_ALIGNMENT - 1);
        let bytes=|rows:u32| u64::from(rows)*u64::from(w)*4;
        let mapped=self.mappable_primary_buffers();
        let data_bytes=bytes(h);
        let data_map=align_map(data_bytes);
        let read_bytes=bytes(kept+tail);
        let read_map=align_map(read_bytes);
        let upload=std::time::Instant::now();
        let a={
            let desc=wgpu::BufferDescriptor {
                label:Some("export_psf_input"), size:data_map,
                usage:U::STORAGE|U::COPY_SRC|if mapped {U::MAP_WRITE} else {U::COPY_DST},
                mapped_at_creation:false,
            };
            let buf=export_tiles::acquire(&self.device, TileSlot::Input, &desc);
            if mapped {
                let slice=buf.slice(..data_map);
                let (tx,rx)=std::sync::mpsc::channel();
                slice.map_async(wgpu::MapMode::Write, move |r|{let _=tx.send(r);});
                self.await_maps(&rx,1);
                slice.get_mapped_range_mut()[..data_bytes as usize]
                    .copy_from_slice(bytemuck::cast_slice(data));
                buf.unmap();
            } else {
                self.queue.census_write_buffer(&buf, 0, bytemuck::cast_slice(data));
            }
            buf
        };
        let upload_ms=upload.elapsed().as_secs_f64()*1000.;
        let b=export_tiles::acquire(&self.device, TileSlot::Output, &wgpu::BufferDescriptor {
            label:Some("export_psf_strip"), size:data_map,
            usage:U::STORAGE|U::COPY_SRC|U::COPY_DST, mapped_at_creation:false,
        });
        // The kept rows begin at zero. With no rolling halo to append,
        // the vertical pass can write directly into the mapped result.
        let direct = mapped && tail == 0;
        let readback=export_tiles::acquire(&self.device, TileSlot::Temp0, &wgpu::BufferDescriptor {
            label:Some("export_psf_readback"), size:read_map,
            usage:U::MAP_READ|U::COPY_DST|if direct {U::STORAGE|U::COPY_SRC} else {U::empty()},
            mapped_at_creation:false,
        });
        let vertical = if direct { &readback } else { &a };
        let uniforms = export_tiles::begin_uniforms(&self.device);
        let fence=(total>cap).then(|| export_tiles::acquire(&self.device, TileSlot::Completion, &wgpu::BufferDescriptor {
            label:Some("export_psf_fence"), size:4,
            usage:U::MAP_READ|U::COPY_DST, mapped_at_creation:false,
        }));
        let k=self.device.tile_constant(&wgpu::util::BufferInitDescriptor {
            label:Some("preview_blur_kernel"),contents:bytemuck::cast_slice(kernel),usage:U::STORAGE});
        let pass=|encoder:&mut AuditCommandEncoder,p:[u32;12],src:&AuditBuffer,dst:&AuditBuffer| {
            let vector=Self::physical_axis4(&p);
            let pipeline=self.cached_pipeline(vector.unwrap_or(source),&layout);
            let uniform=self.device.tile_uniform(&self.queue, "preview_axis_params", bytemuck::cast_slice(&p));
            let bg=self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label:Some("export_psf_pair"),layout:&pipeline.layout,entries:&[
                    AuditBindGroupEntry{binding:0,resource:uniform.as_entire_binding()},
                    AuditBindGroupEntry{binding:1,resource:src.as_entire_binding()},
                    AuditBindGroupEntry{binding:2,resource:k.as_entire_binding()},
                    AuditBindGroupEntry{binding:3,resource:dst.as_entire_binding()},
                ]});
            let mut pass=encoder.begin_compute_pass(&Default::default());
            pass.set_pipeline(&pipeline.pipeline);
            pass.set_bind_group(0,&bg,&[]);
            let lanes=if vector.is_some() {Self::export_axis4_lanes(&p)} else {p[9]};
            pass.dispatch_workgroups(lanes.div_ceil(POINT_WORKGROUP_SIZE),1,1);
        };
        let mut done=0;
        while done<total {
            let mut encoder=self.device.audit_create_command_encoder(&Default::default());
            if done==0 && head>0 {encoder.copy_buffer_to_buffer(&a,0,&b,0,bytes(head));}
            let end=(done+cap).min(total);
            if done<fresh {
                let count=end.min(fresh)-done;
                pass(&mut encoder,[w,h,r,1,reflect,0,w,h,head*w+done,count,0,0],&a,&b);
                done+=count;
            }
            if done<end {
                let mut v=params;
                v[8]=done-fresh;
                v[9]=end-done;
                pass(&mut encoder,v,&b,vertical);
                done=end;
            }
            let (target, map_len)=if done==total {
                if !direct {encoder.copy_buffer_to_buffer(&a,0,&readback,0,bytes(kept));}
                if tail!=0 {encoder.copy_buffer_to_buffer(&b,bytes(h-tail),&readback,bytes(kept),bytes(tail));}
                (&readback, read_map)
            } else {
                let signal=fence.as_ref()?;
                encoder.copy_buffer_to_buffer(if done<=fresh {&b} else {vertical},0,signal,0,4);
                (signal, 4)
            };
            failure_trace::reset();
            THREAD_WAIT_SNAPSHOT.with(|v|v.set(None));
            setup_ms+=setup.elapsed().as_secs_f64()*1000.;
            let mut attempt=ResidentBatchAttempt{stage:ResidentStage::Halation,
                start:std::time::Instant::now(),completed:false};
            let mut submission=self.submit_tracked(encoder.finish());
            let (tx,rx)=std::sync::mpsc::channel();
            target.slice(..map_len).map_async(wgpu::MapMode::Read,move |s|{let _=tx.send(s);});
            self.await_maps(&rx,1);
            submission.complete();
            attempt.completed=true;
            Self::record_batch(ResidentStage::Halation,attempt.start.elapsed().as_secs_f64()*1000.);
            if done==total {break;}
            target.unmap();
            // No submitted or mapped work survives the yield. A cancelled
            // request must never be re-entered with an old partial buffer.
            drop(submission);
            drop(execution);
            if !checkpoint() {return None;}
            execution=self.acquire_dispatch_while(&mut *checkpoint)?;
            if !self.is_healthy() {return None;}
            setup=std::time::Instant::now();
        }
        drop(execution);
        let readback_start=std::time::Instant::now();
        let values:Vec<f32>=bytemuck::cast_slice(&readback.slice(..read_map).get_mapped_range()[..read_bytes as usize]).to_vec();
        readback.unmap();
        uniforms.complete();
        export_tiles::retire(&self.device, TileSlot::Input, &a);
        export_tiles::retire(&self.device, TileSlot::Output, &b);
        export_tiles::retire(&self.device, TileSlot::Temp0, &readback);
        if let Some(f)=fence.as_ref() { export_tiles::retire(&self.device, TileSlot::Completion, f); }
        Self::record_transfer(setup_ms,upload_ms,readback_start);
        (checkpoint() && crate::finite_f32(&values)).then_some(values)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn validate_gaussian_core(&self, img: &ImageBuf, core: [u32; 4]) -> Option<()> {
        let [x, y, w, h] = core;
        let pixels = u64::from(img.width) * u64::from(img.height);
        if x.checked_add(w)? > img.width || y.checked_add(h)? > img.height
            || x > 65535 || y > 65535 || w == 0 || h == 0 || !self.is_healthy()
            || pixels.checked_mul(12)? > self.max_storage_buffer_binding_size().min(self.device.limits().max_buffer_size)
            || pixels * 3 != img.data.len() as u64 { return None; }
        let limit = self.device.limits().max_compute_workgroups_per_dimension;
        point_dispatch_groups(u64::from(w) * u64::from(h), limit)?;
        if img.width.div_ceil(16) > limit || img.height.div_ceil(16) > limit { return None; }
        Some(())
    }

    fn gaussian_command(&self, [w, h]: [u32; 2], core: [u32; 4], sigma: f32,
        [buf_in, buf_mid, buf_out]: [&AuditBuffer; 3], staging: Option<&AuditBuffer>,
    ) -> AuditCommandBuffer {
        let [x, y, cw, ch] = core;
        let output_bytes = u64::from(cw) * u64::from(ch) * 12;
        let radius = fir_blur_radius(sigma);
        let kernel_size = (2 * radius + 1) as usize;

        // Pre-compute normalized Gaussian kernel on CPU.
        let sigma_f64 = sigma as f64;
        let two_sigma_sq = 2.0 * sigma_f64 * sigma_f64;
        let mut kernel = Vec::with_capacity(kernel_size);
        let r_i32 = radius as i32;
        for i in 0..kernel_size {
            let x = (i as i32 - r_i32) as f64;
            kernel.push((-x * x / two_sigma_sq).exp());
        }
        let sum: f64 = kernel.iter().sum();
        let kernel_f32: Vec<f32> = kernel.into_iter().map(|v| (v / sum) as f32).collect();

        let kernel_buf = self
            .device
            .tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some("gaussian_kernel"),
                contents: bytemuck::cast_slice(&kernel_f32),
                usage: wgpu::BufferUsages::STORAGE,
            });

        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            radius: u32,
            _pad: u32,
        }
        let params = Params {
            width: w,
            height: h,
            radius,
            _pad: x | (y << 16), // origin_xy in both separable shaders
        };
        let params_buf = self
            .device
            .tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some("gaussian_params"),
                contents: bytemuck::bytes_of(&params),
                usage: wgpu::BufferUsages::UNIFORM,
            });

        let layout = &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ];
        let h_pipe = self.cached_pipeline(
            if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_H }
            else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") },
            layout,
        );
        let v_pipe = self.cached_pipeline(
            if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_V }
            else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") },
            layout,
        );

        let bg_h = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("bg_blur_h"),
            layout: &h_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: buf_in.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: kernel_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: buf_mid.as_entire_binding(),
                },
            ],
        });
        let bg_v = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("bg_blur_v"),
            layout: &v_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: buf_mid.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: kernel_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: buf_out.as_entire_binding(),
                },
            ],
        });

        let [wg_x, wg_h, wg_v] = gaussian_core_groups(core, h, radius);
        let mut encoder = self.device.audit_create_command_encoder(&Default::default());
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("blur_h"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&h_pipe.pipeline);
            pass.set_bind_group(0, &bg_h, &[]);
            pass.dispatch_workgroups(h_pipe.blur_cols(wg_x), wg_h, 1);
            pass.set_pipeline(&v_pipe.pipeline);
            pass.set_bind_group(0, &bg_v, &[]);
            pass.dispatch_workgroups(v_pipe.blur_cols(wg_x), wg_v, 1);
        }
        if cw == w {
            if let Some(readback) = staging {
                encoder.copy_buffer_to_buffer(buf_out, u64::from(y) * u64::from(w) * 12,
                    readback, 0, output_bytes);
            }
        } else {
            // The horizontal intermediate is now idle. Reuse it for a bitwise
            // RGB gather rather than mapping each padded row or the whole tile.
            let (entry, groups) = region_dispatch(cw, ch, self.device.limits().max_compute_workgroups_per_dimension, "main");
            let pack = self.cached_entry(entry, PACK_DENSITY, &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ]);
            let words = [y * w + x, w, cw, cw * ch];
            let params = self.device.tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some("blur_core_params"), contents: bytemuck::bytes_of(&words),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some("blur_core"), layout: &pack.layout, entries: &[
                    AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                    AuditBindGroupEntry { binding: 1, resource: buf_out.as_entire_binding() },
                    AuditBindGroupEntry { binding: 2, resource: buf_mid.as_entire_binding() },
                ],
            });
            encode_region(&mut encoder, &pack, &bg, groups);
            if let Some(readback) = staging {
                encoder.copy_buffer_to_buffer(buf_mid, 0, readback, 0, output_bytes);
            }
        }
        encoder.finish()
    }

    /// GPU separable Gaussian blur via two FIR passes (horizontal then vertical).
    /// Kernel weights are computed on CPU and uploaded as a storage buffer.
    /// Two ping-pong image buffers minimize allocations.
    pub fn gaussian_blur_gpu(&self, img: &ImageBuf, sigma: f32) -> ImageBuf {
        if sigma <= 0.0 { return img.clone(); }
        if !self.admits_rgb(img, false) {
            return self.fallback_cpu().gaussian_blur(img,sigma);
        }
        self.gaussian_component(img, sigma, None, [0, 0, img.width, img.height])
    }

    fn gaussian_component(&self, img: &ImageBuf, sigma: f32,
        mut shared: Option<&mut Option<[AuditBuffer; 4]>>, core: [u32; 4]) -> ImageBuf {
        // RESOURCE_AUDIT_BEGIN
        #[cfg(feature = "resource-audit")]
        {
            crate::resource_audit::checkpoint("gaussian_blur_enter");
            crate::resource_audit::observe_host("blur_source_scalar",
                crate::resource_audit::HostObservationKind::VecCapacity,
                img.data.capacity() as u64 * std::mem::size_of::<spektrafilm_math::precision::Scalar>() as u64);
        }
        // RESOURCE_AUDIT_END
        let _execution = self.acquire_dispatch();
        #[cfg(feature = "resource-audit")]
        let _owner_device = crate::resource_audit::resident_owners::DeviceScope::begin_backend(self.audit_device_id, &self.audit_pending_writes);
        assert!(self.is_healthy(), "GPU_DEVICE_RETIRED");
        let w = img.width;
        let h = img.height;
        let n_pixels = (w as usize) * (h as usize);
        let img_bytes = n_pixels * 3 * 4;
        let [_, y, cw, ch] = core;
        let output_bytes = u64::from(cw) * u64::from(ch) * 12;
        let aligned = (img_bytes as u64).next_multiple_of(wgpu::MAP_ALIGNMENT);
        let direct = shared.is_some() && !cfg!(feature = "resource-audit")
            && self.mappable_primary_buffers() && aligned <= self.max_storage_buffer_binding_size();
        use wgpu::BufferUsages as U;
        let make_buf = |label: &str, flags| {
            let extra = if direct { flags } else { U::empty() };
            self.device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: if direct { aligned } else { img_bytes as u64 },
                usage: U::STORAGE | U::COPY_DST | U::COPY_SRC | extra,
                mapped_at_creation: extra.contains(U::MAP_WRITE),
            })
        };
        let cached = shared.as_deref_mut().and_then(Option::take);
        let upload = cached.is_none();
        let [buf_in, buf_mid, buf_out, readback] = cached.unwrap_or_else(|| {
            let input = make_buf("blur_in", U::MAP_WRITE);
            let mid = make_buf("blur_mid", if cw == w { U::empty() } else { U::MAP_READ });
            let output = make_buf("blur_out", if cw == w { U::MAP_READ } else { U::empty() });
            #[cfg(not(feature = "resource-audit"))]
            if direct {
                let result = if cw == w { &output } else { &mid };
                let read = result.clone();
                return [input, mid, output, read];
            }
            [input, mid, output, self.device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some("blur_readback"), size: output_bytes,
                usage: U::MAP_READ | U::COPY_DST, mapped_at_creation: false,
            })]
        });

        #[cfg(not(feature = "resource-audit"))]
        if upload && direct { Self::write_gaussian_input(&buf_in, img); }
        if upload && !direct {
            let input_f32 = scalars_to_f32(&img.data);
            // RESOURCE_AUDIT_BEGIN
            #[cfg(feature = "resource-audit")]
            {
                match &input_f32 {
                    Cow::Owned(values) => crate::resource_audit::observe_host("blur_upload_f32",
                        crate::resource_audit::HostObservationKind::VecCapacity, values.capacity() as u64 * 4),
                    Cow::Borrowed(values) => crate::resource_audit::observe_host("blur_upload_borrowed",
                        crate::resource_audit::HostObservationKind::BorrowedPayload, values.len() as u64 * 4),
                }
            }
            // RESOURCE_AUDIT_END
            self.queue
                .census_write_buffer(&buf_in, 0, bytemuck::cast_slice(&input_f32));
        }

        let command = self.gaussian_command([w, h], core, sigma,
            [&buf_in, &buf_mid, &buf_out], (!direct).then_some(&readback));
        // A non-box Front (highlight boost, dual diffusion, or factor 1)
        // also uses one standalone submission per Gaussian. Include it in
        // telemetry even when the caller cannot reuse the source upload.
        failure_trace::reset();
        THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
        let mut observed = ResidentBatchAttempt {stage: ResidentStage::CameraOptics,
            start: std::time::Instant::now(), completed: false};
        let mut submission = self.submit_tracked(command);

        let offset = if direct && cw == w { u64::from(y) * u64::from(w) * 12 } else { 0 };
        let pad = offset % wgpu::MAP_ALIGNMENT;
        let end = if direct { (offset + output_bytes).next_multiple_of(wgpu::MAP_ALIGNMENT) }
            else { output_bytes };
        let slice = readback.slice(offset - pad..end);
        let (tx, rx) = std::sync::mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |r| {
            let _ = tx.send(r);
        });
        self.await_maps(&rx, 1);
        submission.complete();
        observed.completed = true;
        Self::record_batch(observed.stage, observed.start.elapsed().as_secs_f64()*1000.);
        // Only this completed session owns the readback and scratch planes.
        #[cfg(not(feature = "resource-audit"))]
        drop(_execution);
        let data = slice.get_mapped_range();
        let packed = &data[pad as usize..][..output_bytes as usize];
        self.check_blur_output(bytemuck::cast_slice(packed));
        #[cfg(any(feature = "resource-audit", not(feature = "precision-f64")))]
        let out_f32: Vec<f32> = bytemuck::cast_slice(packed).to_vec();
        #[cfg(all(not(feature = "resource-audit"), feature = "precision-f64"))]
        let values = bytemuck::cast_slice::<u8, f32>(packed).iter().copied().map(f64::from).collect();
        drop(data);
        readback.unmap();
        if let Some(slot) = shared {
            *slot = Some([buf_in, buf_mid, buf_out, readback]);
        }

        // RESOURCE_AUDIT_BEGIN
        #[cfg(feature = "resource-audit")]
        {
            crate::resource_audit::checkpoint("gaussian_blur_readback");
        }
        // RESOURCE_AUDIT_END
        #[cfg(any(feature = "resource-audit", not(feature = "precision-f64")))]
        let values = f32_to_scalars(out_f32);
        ImageBuf::from_data(cw, ch, values)
    }

    /// Blur `img` with every sigma in `sigmas`, all within a single command
    /// buffer. One upload, N pairs of H/V dispatches, one submit, one
    /// readback that fans out into N output `ImageBuf`s.
    ///
    /// Used by halation (multi-bounce blurs of the same source) and any
    /// caller that needs the same input at several radii.
    pub fn gaussian_blur_multi_gpu(&self, img: &ImageBuf, sigmas: &[f32]) -> Vec<ImageBuf> {
        if sigmas.is_empty() { return Vec::new(); }
        if !self.admits_rgb(img, false) {
            return self.fallback_cpu().gaussian_blur_multi(img,sigmas);
        }
        if sigmas.iter().any(|&s| s <= 0.0) {
            return sigmas.iter().map(|&s| self.gaussian_blur_gpu(img,s)).collect();
        }
        // RESOURCE_AUDIT_BEGIN
        #[cfg(feature = "resource-audit")]
        {
            crate::resource_audit::checkpoint("gaussian_multi_enter");
            crate::resource_audit::observe_host("blur_source_scalar",
                crate::resource_audit::HostObservationKind::VecCapacity,
                img.data.capacity() as u64 * std::mem::size_of::<spektrafilm_math::precision::Scalar>() as u64);
        }
        // RESOURCE_AUDIT_END
        let _execution = self.acquire_dispatch();
        #[cfg(feature = "resource-audit")]
        let _owner_device = crate::resource_audit::resident_owners::DeviceScope::begin_backend(self.audit_device_id, &self.audit_pending_writes);

        let w = img.width;
        let h = img.height;
        let n_pixels = (w as usize) * (h as usize);
        let img_bytes = n_pixels * 3 * 4;

        let make_buf = |label: &str| {
            self.device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: img_bytes as u64,
                usage: wgpu::BufferUsages::STORAGE
                    | wgpu::BufferUsages::COPY_DST
                    | wgpu::BufferUsages::COPY_SRC,
                mapped_at_creation: false,
            })
        };

        // Input is uploaded once. Mid is shared between the H and V passes
        // of each sigma — wgpu inserts a barrier between compute passes so
        // pass N's H write of `mid` waits on pass N-1's V read.
        let buf_in = make_buf("blur_multi_in");
        let buf_mid = make_buf("blur_multi_mid");

        let input_f32 = scalars_to_f32(&img.data);
        // RESOURCE_AUDIT_BEGIN
        #[cfg(feature = "resource-audit")]
        {
            match &input_f32 {
                Cow::Owned(values) => crate::resource_audit::observe_host("blur_upload_f32",
                    crate::resource_audit::HostObservationKind::VecCapacity, values.capacity() as u64 * 4),
                Cow::Borrowed(values) => crate::resource_audit::observe_host("blur_upload_borrowed",
                    crate::resource_audit::HostObservationKind::BorrowedPayload, values.len() as u64 * 4),
            }
        }
        // RESOURCE_AUDIT_END
        self.queue
            .census_write_buffer(&buf_in, 0, bytemuck::cast_slice(&input_f32));

        // One output buffer per sigma.
        let bufs_out: Vec<_> = (0..sigmas.len())
            .map(|i| make_buf(&format!("blur_multi_out_{i}")))
            .collect();

        // Pipelines (cached across calls).
        let layout = &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ];
        let h_pipe = self.cached_pipeline(
            if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_H }
            else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") },
            layout,
        );
        let v_pipe = self.cached_pipeline(
            if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_V }
            else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") },
            layout,
        );

        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            radius: u32,
            _pad: u32,
        }

        // Pre-build per-sigma kernel/params/bind groups. The struct owns
        // the kernel/params buffers so they outlive the encoder.
        #[allow(dead_code)]
        struct PerSigma {
            params_buf: AuditBuffer,
            kernel_buf: AuditBuffer,
            bg_h: AuditBindGroup,
            bg_v: AuditBindGroup,
        }

        let per_sigma: Vec<PerSigma> = sigmas
            .iter()
            .enumerate()
            .map(|(i, &sigma)| {
                let radius = fir_blur_radius(sigma);
                let kernel_size = (2 * radius + 1) as usize;
                let sigma_f64 = sigma as f64;
                let two_sigma_sq = 2.0 * sigma_f64 * sigma_f64;
                let r_i32 = radius as i32;
                let mut kernel = Vec::with_capacity(kernel_size);
                for k in 0..kernel_size {
                    let x = (k as i32 - r_i32) as f64;
                    kernel.push((-x * x / two_sigma_sq).exp());
                }
                let sum: f64 = kernel.iter().sum();
                let kernel_f32: Vec<f32> = kernel.into_iter().map(|v| (v / sum) as f32).collect();

                let kernel_buf =
                    self.device
                        .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                            label: Some(&format!("blur_multi_kernel_{i}")),
                            contents: bytemuck::cast_slice(&kernel_f32),
                            usage: wgpu::BufferUsages::STORAGE,
                        });

                let params = Params {
                    width: w,
                    height: h,
                    radius,
                    _pad: 0,
                };
                let params_buf =
                    self.device
                        .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                            label: Some(&format!("blur_multi_params_{i}")),
                            contents: bytemuck::bytes_of(&params),
                            usage: wgpu::BufferUsages::UNIFORM,
                        });

                let bg_h = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some(&format!("bg_blur_multi_h_{i}")),
                    layout: &h_pipe.layout,
                    entries: &[
                        AuditBindGroupEntry {
                            binding: 0,
                            resource: params_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 1,
                            resource: buf_in.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 2,
                            resource: kernel_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 3,
                            resource: buf_mid.as_entire_binding(),
                        },
                    ],
                });
                let bg_v = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some(&format!("bg_blur_multi_v_{i}")),
                    layout: &v_pipe.layout,
                    entries: &[
                        AuditBindGroupEntry {
                            binding: 0,
                            resource: params_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 1,
                            resource: buf_mid.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 2,
                            resource: kernel_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 3,
                            resource: bufs_out[i].as_entire_binding(),
                        },
                    ],
                });

                PerSigma {
                    params_buf,
                    kernel_buf,
                    bg_h,
                    bg_v,
                }
            })
            .collect();

        // One readback buffer per sigma — wgpu caps a single buffer at
        // ~256 MB on Metal, so a 4×6 MP combined readback would overflow.
        // Per-sigma buffers stay well under the cap (72 MB at 6 MP).
        let readbacks: Vec<_> = (0..sigmas.len())
            .map(|i| {
                self.device.census_create_buffer(&wgpu::BufferDescriptor {
                    label: Some(&format!("blur_multi_readback_{i}")),
                    size: img_bytes as u64,
                    usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
                    mapped_at_creation: false,
                })
            })
            .collect();

        let wg_x = w.div_ceil(16);
        let wg_y = h.div_ceil(16);
        let mut encoder = self.device.audit_create_command_encoder(&Default::default());
        for (i, ps) in per_sigma.iter().enumerate() {
            {
                let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some(&format!("blur_multi_h_{i}")),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&h_pipe.pipeline);
                pass.set_bind_group(0, &ps.bg_h, &[]);
                pass.dispatch_workgroups(h_pipe.blur_cols(wg_x), wg_y, 1);
            }
            {
                let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some(&format!("blur_multi_v_{i}")),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&v_pipe.pipeline);
                pass.set_bind_group(0, &ps.bg_v, &[]);
                pass.dispatch_workgroups(v_pipe.blur_cols(wg_x), wg_y, 1);
            }
            encoder.copy_buffer_to_buffer(&bufs_out[i], 0, &readbacks[i], 0, img_bytes as u64);
        }
        // `per_sigma` and `bufs_out` are alive until the function returns,
        // which is after `queue.submit()` — so all referenced buffers stay
        // valid for the encoded work.
        let mut submission = self.submit_tracked(encoder.finish());

        // Map every readback with a finite wait; late callbacks tolerate the
        // receiver being dropped after timeout.
        let (tx, rx) = std::sync::mpsc::channel();
        for rb in &readbacks {
            let tx = tx.clone();
            rb.slice(..).map_async(wgpu::MapMode::Read, move |r| { let _ = tx.send(r); });
        }
        drop(tx);
        self.await_maps(&rx, readbacks.len());
        submission.complete();

        let mut out_imgs = Vec::with_capacity(sigmas.len());
        for rb in &readbacks {
            let slice = rb.slice(..);
            let data = slice.get_mapped_range();
            let chunk: Vec<f32> = bytemuck::cast_slice(&data).to_vec();
            self.check_blur_output(&chunk);
            out_imgs.push(ImageBuf::from_data(w, h, f32_to_scalars(chunk)));
            drop(data);
            rb.unmap();
        }

        // RESOURCE_AUDIT_BEGIN
        #[cfg(feature = "resource-audit")]
        {
            crate::resource_audit::checkpoint("gaussian_multi_complete");
        }
        // RESOURCE_AUDIT_END
        out_imgs
    }

    /// GPU-resident pipeline: runs the front pass (hanatos LUT lookup or
    /// mallett matmul), highlight boost, camera diffusion/lens blur,
    /// halation, density curves, DIR, grain, print spectral, enlarger
    /// diffusion, scan spectral, glare, gamut compression, scanner lens blur,
    /// and unsharp as a single command buffer with ping-pong image storage.
    /// Only one upload at the start and one readback at the end.
    pub fn run_film_chain(&self, p: &crate::FilmChainParams<'_>) -> ImageBuf {
        self.run_film_chain_controlled(p, &mut || true).expect("uncontrolled resident chain cancelled")
    }

    fn run_film_chain_controlled(&self, p: &crate::FilmChainParams<'_>,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf> {
        self.run_film_chain_capture_controlled(p, None, checkpoint)
    }

    fn run_film_chain_capture_controlled(&self, p: &crate::FilmChainParams<'_>,
        capture: Option<&mut crate::FilmDensityCapture>,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf> {
        self.run_film_chain_capture_controlled_impl::<false>(p, None, None, capture, checkpoint)
    }

    // The true specialization is a private test oracle for the old empty-fence
    // schedule. Production always skips it; shader work and arithmetic are identical.
    fn run_film_chain_capture_controlled_impl<const RETAIN_EMPTY_GLARE_FENCE: bool>(
        &self, p: &crate::FilmChainParams<'_>,
        compact: Option<FinishRegion>,
        partial: Option<ExportReadback>,
        capture: Option<&mut crate::FilmDensityCapture>,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf> {
        let rgb = self.run_chain_f32::<RETAIN_EMPTY_GLARE_FENCE>(
            p, compact, partial, capture, checkpoint, None, None, None)?;
        Some(ImageBuf::from_data(rgb.width, rgb.height, f32_to_scalars(rgb.data)))
    }

    fn run_chain_f32<const RETAIN_EMPTY_GLARE_FENCE: bool>(
        &self, p: &crate::FilmChainParams<'_>,
        compact: Option<FinishRegion>, partial: Option<ExportReadback>,
        capture: Option<&mut crate::FilmDensityCapture>,
        checkpoint: &mut dyn FnMut() -> bool, upload:Option<&crate::ExportInput>,
        preview: Option<&mut preview_tiles::Tile>,
        quick: Option<&mut crate::QuickCapture>) -> Option<crate::ExportRgb> {
        match self.run_chain_io::<RETAIN_EMPTY_GLARE_FENCE>(
            p, compact, partial, capture, checkpoint, upload, preview, None, quick, None)? {
            #[cfg(not(feature = "resource-audit"))]
            ChainReadback::Pending => None,
            ChainReadback::Owned(rgb) => Some(rgb),
            ChainReadback::PreviewWritten { .. } => None,
        }
    }

    fn export_window(&self, params: &crate::FilmChainParams<'_>, core: [u32;4], has_capture: bool)
        -> Option<(Option<ExportReadback>, Option<FinishRegion>)> {
        use crate::{ChainStart, ChainStop};
        if !self.is_healthy() || !params.image.is_f32() { return None; }
        let [x,y,w,h] = core;
        let (iw,ih) = (params.image.width(), params.image.height());
        if w == 0 || h == 0 || x.checked_add(w)? > iw || y.checked_add(h)? > ih { return None; }
        let partial = match (params.start_at, params.stop_after) {
            (ChainStart::Rgb, ChainStop::FilmLog | ChainStop::ScatteredRaw)
            | (ChainStart::PostHalationRaw, ChainStop::FilmLog) if !has_capture =>
                Some(ExportReadback::Log(core)),
            (ChainStart::FilmLog | ChainStart::Rgb, ChainStop::Full)
                if params.unsharp.is_none() && params.scanner_lens_blur_px.is_none() => None,
            _ => return None,
        };
        let compact = FinishRegion::plan(params, core).or_else(|| {
            (!cfg!(feature = "resource-audit")
                && params.image.is_f32()
                && params.start_at == ChainStart::Rgb
                && params.stop_after == ChainStop::Full
                && params.gamut.as_ref().is_none_or(|g| g.mode == 3))
                .then(|| FinishRegion::for_core(params, core))
                .flatten()
        });
        Some((partial, compact))
    }

    #[cfg(not(feature = "resource-audit"))]
    fn submit_export_rgb<'a>(
        &'a self, p: &crate::FilmChainParams<'_>, core: [u32; 4],
        input: &crate::ExportInput, capture: Option<&crate::FilmDensityCapture>,
        checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<crate::ExportSubmission<'a>> {
        let (partial, compact) = self.export_window(p, core, capture.is_some())?;
        let mut ticket = None;
        let mut request = capture.filter(|tap| tap.valid_for(p.image.width(), p.image.height()))
            .map(|v| crate::FilmDensityCapture { samples: v.samples.clone(), result: None });
        let result = self.run_chain_io::<false>(p, compact, partial, request.as_mut(), checkpoint,
            Some(input), None, None, None, Some((&mut ticket, core)))?;
        match result {
            ChainReadback::Pending => ticket,
            ChainReadback::PreviewWritten { .. } => None,
            ChainReadback::Owned(mut rgb) => {
                // Cold table generation, staging devices, and unsupported
                // scratch schedules complete synchronously. This keeps the
                // overlap admission at one extra primary, even on the cold tile.
                if compact.is_none() && !crate::finite_f32(&rgb.data) { return None; }
                let [_, _, w, h] = core;
                if (rgb.width, rgb.height) != (w, h) {
                    if (rgb.width, rgb.height) != (p.image.width(), p.image.height()) { return None; }
                    let region = FinishRegion { window: [0,0,rgb.width,rgb.height], core };
                    (rgb.width, rgb.height) = region.trim(&mut rgb.data);
                }
                Some(crate::ExportSubmission { resolve: Some(Box::new(move |publish, tap| {
                    if let (Some(tap), Some(saved)) = (tap, request) {
                        if tap.samples == saved.samples { tap.result = saved.result; }
                    }
                    publish.then_some(rgb)
                })) })
            }
        }
    }

    fn run_chain_io<'gpu, const RETAIN_EMPTY_GLARE_FENCE: bool>(
        &'gpu self, p: &crate::FilmChainParams<'_>,
        compact: Option<FinishRegion>,
        partial: Option<ExportReadback>,
        mut capture: Option<&mut crate::FilmDensityCapture>,
        checkpoint: &mut dyn FnMut() -> bool, upload:Option<&crate::ExportInput>,
        preview: Option<&mut preview_tiles::Tile>,
        preview_out: Option<&mut crate::PreviewOutput<'_>>,
        mut quick: Option<&mut crate::QuickCapture>,
        _defer: Option<(&mut Option<crate::ExportSubmission<'gpu>>, [u32; 4])>,
    ) -> Option<ChainReadback> {
        // This route cannot accept an external crop, capture a density tail
        // or consume an unrelated upload. All other callers need packed pixels.
        let spatial_preview = preview.is_none() && preview_out.as_deref().is_some_and(|out| {
            out.region_core().is_some() && match (p.start_at, p.stop_after, partial) {
                (crate::ChainStart::Rgb, crate::ChainStop::ScatteredRaw, Some(ExportReadback::ScatterBoxes(core))) =>
                    out.scatter_boxes && out.region_core() == Some(core),
                (crate::ChainStart::Rgb, crate::ChainStop::ScatteredRaw, None)
                | (crate::ChainStart::PostHalationRaw, crate::ChainStop::FilmLog, None) => !out.scatter_boxes,
                _ => false,
            }
        });
        let preview_in = match (p.image, preview_out.as_ref()) {
            (crate::ChainImage::Preview(input), Some(dest)) if dest.matches(input)
                && compact.is_none() && (spatial_preview || (preview.is_some() && partial.is_none()))
                && capture.is_none() && upload.is_none() && quick.is_none() => Some(input),
            (crate::ChainImage::Preview(_), _) | (_, Some(_)) => return None,
            _ => None,
        };
        let compact = compact.or_else(|| FinishRegion::for_preview(p,
            preview_out.as_deref()?, preview.as_deref()?));
        let original_region = preview_out.as_deref().and_then(|out| out.region_core()).is_some();
        let compact_batches = preview_in.is_some() && compact.is_some()
            && p.camera_lens_blur_px.is_none()
            && p.halation.as_ref().is_none_or(|h| h.back_reflection.is_none());
        let original_batches = original_region && compact_batches;
        // The proof and each larger fill use the same gate. With two
        // 98-pixel grain margins, even a full 514² payload retains at
        // most 710² pixels, safely below the compact threshold at 1 MP.
        let supports_original_patch = original_batches && p.diffusion.is_none()
            && p.halation.as_ref().is_none_or(|h| h.export_optics)
            && p.grain.as_ref().is_none_or(|g| (0.0..=32.0).contains(&g.grain_blur))
            && compact.is_some_and(|r| r.core[2] <= 514 && r.core[3] <= 514);
        let large_original = original_region && p.image.pixel_count() > 1024 * 1024;
        if large_original && !supports_original_patch { return None; }
        let preview_readback = preview.is_some();
        let pool = preview.as_ref().is_some_and(|t| t.pool) || spatial_preview;
        let replay = preview.as_ref().is_some_and(|t| t.replay.is_some());
        // Only a fenced phase may transfer a scratch owner to the next stage.
        let phase_pool = pool && p.stage_batched;
        #[cfg(not(feature = "resource-audit"))]
        if (pool || upload.is_some()) && !p.stage_batched { export_tiles::discard_temps(&self.device); }
        if let Some(capture) = capture.as_deref_mut() { capture.result = None; }
        if let Some(media)=&p.neutral_media {
            if !media.valid() || p.scan_film!=media.paper_omitted {return None;}
            if media.film_omitted && ((p.grain.is_some() && media.grain_reference.is_none()) || p.dir_couplers.is_some() || p.halation.is_some()) {return None;}
        }
        let omitted_film=p.neutral_media.as_ref().is_some_and(|m|m.film_omitted);
        // RESOURCE_AUDIT_BEGIN
        #[cfg(feature = "resource-audit")]
        {
            crate::resource_audit::checkpoint("resident_enter");
            match p.image {
                crate::ChainImage::F64(img) => crate::resource_audit::observe_host("resident_source_scalar",
                    crate::resource_audit::HostObservationKind::VecCapacity,
                    img.data.capacity() as u64 * std::mem::size_of::<spektrafilm_math::precision::Scalar>() as u64),
                crate::ChainImage::Uploaded(input, _, _) => crate::resource_audit::observe_host("resident_source_f32_slice",
                    crate::resource_audit::HostObservationKind::BorrowedPayload, input.len() as u64 * 4),
                crate::ChainImage::F32(values, _, _) => crate::resource_audit::observe_host("resident_source_f32_slice",
                    crate::resource_audit::HostObservationKind::BorrowedPayload, values.len() as u64 * 4),
                crate::ChainImage::Preview(input) => crate::resource_audit::observe_host("resident_source_f32_slice",
                    crate::resource_audit::HostObservationKind::BorrowedPayload, input.sample_count() as u64 * 4),
            }
            if let Some(request) = capture.as_deref() {
                crate::resource_audit::observe_host("density_sample_requests",
                    crate::resource_audit::HostObservationKind::VecCapacity,
                    request.samples.capacity() as u64 * std::mem::size_of::<crate::FilmDensitySample>() as u64);
            }
        }
        // RESOURCE_AUDIT_END
        THREAD_RESIDENT_PROGRESS.with(|v| v.set(None));
        THREAD_RESIDENT_FAILURE.with(|v| v.set(None));
    THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
        if !checkpoint() { return None; }
        // Chain stop mode (banded diffusion pre-pass taps the chain mid-way).
        // `past_front` is false only for ChainStop::Front, which returns the
        // raw film exposure right after the front pass + highlight boost;
        // `past_print` is false except for ChainStop::Full, skipping the
        // stages downstream of the enlarger-diffusion point.
        let stop = p.stop_after;
        let runs_front = !replay && p.start_at == crate::ChainStart::Rgb;
        // A film-log tile already includes camera optics, scatter and highlight
        // boost. Resume at sensitometry, preserving the full grain/print halo.
        let print_from_log = p.start_at == crate::ChainStart::FilmLog && stop == crate::ChainStop::PrintLinear;
        if print_from_log && (p.scan_film || !p.defer_gamut_to_cpu || p.image.f32_data().is_none()
            || partial.is_some() || compact.is_some() || capture.is_some() || quick.is_some()
            || preview.is_some() || upload.is_some()) { return None; }
        if !(runs_front || (p.start_at == crate::ChainStart::PostHalationRaw && stop == crate::ChainStop::FilmLog)
            || stop == crate::ChainStop::Full || print_from_log
            || (p.start_at == crate::ChainStart::FilmLog && stop == crate::ChainStop::CorrectedDensity)) { return None; }
        let past_front = stop != crate::ChainStop::Front;
        let runs_density = !replay && past_front && stop != crate::ChainStop::ScatteredRaw && stop != crate::ChainStop::FilmLog
            && p.start_at != crate::ChainStart::CorrectedDensity;
        let runs_finish = past_front && !matches!(stop, crate::ChainStop::ScatteredRaw | crate::ChainStop::FilmLog | crate::ChainStop::CorrectedDensity);
        let past_print = stop == crate::ChainStop::Full;
        let camera_optics = runs_front && past_front;
        let enlarger_mix = past_print && !p.scan_film;
        let boost = p.highlight_boost.as_ref().filter(|_| runs_front);

        if boost.is_some_and(|h|!h.valid_headroom() || (h.headroom_ev>0. && h.boost_ev<0.)) {return None;}
        // New physical PSFs retain their complete support. Reject impossible
        // kernels before allocating or dispatching, allowing the CPU fallback.
        if let Some(components) = p.halation.as_ref().filter(|_| camera_optics).and_then(|h| h.back_reflection.as_ref()) {
            if p.image.width() > i32::MAX as u32 / 2 || p.image.height() > i32::MAX as u32 / 2 { return None; }
            let mut bytes = 0u64;
            for component in components {
                if component.weight.iter().any(|v| !v.is_finite()) { return None; }
                for sigma in component.sigma_px {
                    let radius = crate::back_reflection_fir_radius(sigma)?;
                    bytes = bytes.checked_add((u64::from(radius) * 2 + 1) * 4)?;
                }
            }
            if bytes > self.max_storage_buffer_binding_size() || bytes > self.device.limits().max_buffer_size { return None; }
        }
        let mut grain_core_packed = false;
        let mut execution = Some(self.acquire_dispatch_while(||true)?);
        #[cfg(not(feature = "resource-audit"))]
        let mut submitted_writes = THREAD_WRITES.with(std::cell::Cell::get);
        #[cfg(feature = "resource-audit")]
        let _owner_device = crate::resource_audit::resident_owners::DeviceScope::begin_backend(self.audit_device_id, &self.audit_pending_writes);
        if !self.is_healthy() { return None; }
        let pixels = u64::from(p.image.width()) * u64::from(p.image.height());
        if pixels == 0 || pixels > u64::from(u32::MAX) / 3 { return None; }
        let aligned_img_bytes = (pixels * 12).next_multiple_of(wgpu::MAP_ALIGNMENT);
        let limits = self.device.limits();
        if aligned_img_bytes > self.max_storage_buffer_binding_size().min(limits.max_buffer_size)
            || p.image.width().max(p.image.height()).div_ceil(16) > limits.max_compute_workgroups_per_dimension {
            return None;
        }
        #[cfg(not(feature = "resource-audit"))]
        if spatial_preview {
            let n = aligned_img_bytes;
            // The physical preview already admits 28 MiB of resident
            // surfaces. Charge unused capacity once, including the fence.
            let spare = (28u64 << 20).saturating_sub(4 * n + 4);
            export_tiles::trim_physical(&self.device, [n, n, n, n, 0, 4, 0, 0, 0], spare);
        }
        let points = boost.map_or(pixels as u32, |hp| highlight_dispatch_values(pixels as u32, hp.headroom_ev));
        point_dispatch_groups(u64::from(points), limits.max_compute_workgroups_per_dimension)?;
        let len = match p.image {
            crate::ChainImage::F64(img) => img.data.len(),
            crate::ChainImage::F32(values, _, _) => values.len(),
            crate::ChainImage::Uploaded(input, _, _) => input.len(),
            crate::ChainImage::Preview(tile) => tile.sample_count(),
        };
        if len as u64 != pixels * 3 { return None; }
        let t_start = std::time::Instant::now();
        // Pull all references into locals so the existing body below
        // doesn't need a rewrite — only the param sources change.
        //
        // Chain input: dims plus the f32 upload pixels. The export fast path
        // supplies f32 data directly so no n*24-byte f64 image is ever built;
        // the f64 path converts here (the converted copy is dropped right
        // after the upload below).
        struct ChainDims {
            width: u32,
            height: u32,
        }
        impl ChainDims {
            fn pixel_count(&self) -> usize {
                self.width as usize * self.height as usize
            }
        }
        let image = ChainDims { width: p.image.width(), height: p.image.height() };
        let input_f32 = match p.image {
            crate::ChainImage::F64(img) => Some(scalars_to_f32(&img.data)),
            crate::ChainImage::F32(data, _, _) => Some(std::borrow::Cow::Borrowed(data)),
            crate::ChainImage::Uploaded(input, _, _) => input.cpu_data().map(std::borrow::Cow::Borrowed),
            crate::ChainImage::Preview(_) => None,
        };
        // RESOURCE_AUDIT_BEGIN
        #[cfg(feature = "resource-audit")]
        {
            if let Some(Cow::Owned(values)) = &input_f32 {
                crate::resource_audit::observe_host("resident_upload_f32",
                    crate::resource_audit::HostObservationKind::VecCapacity, values.capacity() as u64 * 4);
            }
        }
        // RESOURCE_AUDIT_END
        for field in [p.diffusion_scattered.as_ref().filter(|_| camera_optics),
                      p.enlarger_scattered.as_ref().filter(|_| enlarger_mix)].into_iter().flatten() {
            assert!(field.valid_for_input(image.width, image.height, preview_in), "GPU_INVALID_FIELD_CROP");
            // RESOURCE_AUDIT_BEGIN
            #[cfg(feature = "resource-audit")]
            {
                crate::resource_audit::observe_host("external_field_slice",
                    crate::resource_audit::HostObservationKind::BorrowedPayload, field.field.len() as u64 * 4);
            }
            // RESOURCE_AUDIT_END
            let crop = crate::DiffusionScatteredGpu::required_crop(field.small_w, field.small_h,
                field.d, field.band_x0, field.band_y0, image.width, image.height).unwrap();
            assert!(u64::from(crop[2]) * u64::from(crop[3]) * 12 <= self.max_storage_buffer_binding_size(), "GPU_FIELD_BINDING_LIMIT");
        }
        let coordinate_valid = |offset: u32, full_width: u32| {
            full_width >= image.width && offset % full_width <= full_width - image.width
                && u64::from(offset) + u64::from(image.height - 1) * u64::from(full_width)
                    + u64::from(image.width - 1) <= u64::from(u32::MAX)
        };
        assert!(p.grain.as_ref().is_none_or(|g| coordinate_valid(g.pixel_offset, g.full_width))
            && p.glare.as_ref().is_none_or(|g| coordinate_valid(g.pixel_offset, g.full_width)), "GPU_INVALID_TILE_COORDINATES");
        // The cached finite result and optional GPU upload belong to the
        // exact same immutable slice, including its length. Keep validating
        // borrowed, converted or unrelated images independently.
        let upload = match p.image {
            crate::ChainImage::Uploaded(source, _, _) => {
                Some(upload.filter(|v| std::ptr::eq(*v, source) && v.all_finite())?)
            }
            _ => upload.filter(|input| input_f32.as_deref()
                .is_some_and(|pixels| std::ptr::eq(input.as_ref(), pixels))),
        };
        if let Some(src) = input_f32.as_deref() {
            assert!(upload.map_or_else(|| crate::finite_f32(src),
                crate::ExportInput::all_finite), "GPU_INVALID_INPUT");
        }
        let film_log_exposure = p.film_log_exposure;
        let film_density_curves_normalized = p.film_density_curves_normalized;
        let film_gamma = p.film_gamma;
        let film_channel_density = p.film_channel_density;
        let film_base_density = p.film_base_density;
        let print_illuminant = p.print_illuminant;
        let print_sensitivity = p.print_sensitivity;
        let print_normalization_factor = p.print_normalization_factor;
        let print_log_exposure = p.print_log_exposure;
        let print_density_curves = p.print_density_curves;
        let print_gamma = p.print_gamma;
        let preflash = p.preflash;
        let print_channel_density = p.print_channel_density;
        let print_base_density = p.print_base_density;
        let viewing_illuminant = p.viewing_illuminant;
        let scan_normalization = p.scan_normalization;
        let scan_xyz_to_rgb = p.scan_xyz_to_rgb;

        let n_pixels = image.pixel_count() as u32;
        let img_bytes = n_pixels as usize * 3 * 4;
        // Reserve a tail in the one required output mapping. Reject unsupported
        // capture requests before allocation; the main export remains valid.
        let capture_bytes = capture.as_deref().filter(|request|
            p.stop_after == crate::ChainStop::Full && request.valid_for(image.width, image.height))
            .and_then(|request| {
                let bytes = (request.samples.len() as u64).checked_mul(12)?;
                let total = (img_bytes as u64).checked_add(bytes)?.checked_next_multiple_of(wgpu::MAP_ALIGNMENT)?;
                let limits = self.device.limits();
                // Conservative for both paths: direct-map buf_b is also bound
                // as storage, while ordinary readback is COPY_DST | MAP_READ.
                (total <= limits.max_buffer_size && total <= self.max_storage_buffer_binding_size()
                    && (request.samples.len() as u32).div_ceil(64) <= limits.max_compute_workgroups_per_dimension)
                    .then_some(bytes)
            }).unwrap_or(0);

        let neutral_grain_reference = p.neutral_media.as_ref().and_then(|m| m.grain_reference);
        if runs_finish && neutral_grain_reference.is_some() && p.grain.is_none() { return None; }

        let [ox, oy, cw, ch] = compact.map_or([0, 0, image.width, image.height], |r| r.window);
        let (mapped_w,mapped_h) = match partial {
            None => (cw,ch),
            Some(ExportReadback::Log([_,_,w,h])) => (w,h),
            Some(ExportReadback::ScatterBoxes([_,_,w,h])) => (w.div_ceil(4), h.div_ceil(4)),
            Some(ExportReadback::Boxes(d)) => (image.width.div_ceil(d), image.height.div_ceil(d)),
        };
        let final_bytes = mapped_w as usize * mapped_h as usize * 12;
        // Only the whole-frame interactive pass requests these two tails.
        // Neither tail is ever storage-bound: copying buf_b into itself would
        // be invalid even if source and destination ranges did not overlap.
        let quick_bytes = if quick.is_some() {
            if !crate::QuickCapture::supports_shape(image.width, image.height)
                || p.stage_batched || p.start_at != crate::ChainStart::Rgb
                || stop != crate::ChainStop::Full || p.defer_gamut_to_cpu
                || partial.is_some() || compact.is_some() || capture.is_some()
                || preview_readback || upload.is_some() || img_bytes != final_bytes {
                return None;
            }
            let bytes = (img_bytes as u64).checked_mul(2)?;
            if bytes.checked_add(img_bytes as u64)?.checked_next_multiple_of(wgpu::MAP_ALIGNMENT)? > self.device.limits().max_buffer_size { return None; }
            bytes
        } else { 0 };

        // Ping-pong image buffers (each holds H*W*3 f32 values).
        let make_img_buf = |label: &str| {
            let desc = wgpu::BufferDescriptor {
                label: Some(label), size: img_bytes as u64,
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST
                    | wgpu::BufferUsages::COPY_SRC,
                mapped_at_creation: false,
            };
            #[cfg(not(feature="resource-audit"))]
            if pool || upload.is_some() {
                return export_tiles::acquire(&self.device, TileSlot::Input, &desc);
            }
            self.device.census_create_buffer(&desc)
        };
        let mappable = self.mappable_primary_buffers();

        // buf_a is the input/ping-pong buffer. The dominant per-frame cost was
        // the input upload: `queue.write_buffer` stages CPU→GPU through a slow
        // (~0.5 GB/s) blit on this unified-memory GPU. With
        // MAPPABLE_PRIMARY_BUFFERS we create buf_a already mapped (MAP_WRITE)
        // and memcpy the input straight into its (shared) memory — no staging.
        let upload_start = std::time::Instant::now();
        #[cfg(not(feature="resource-audit"))]
        let mut prepared = upload.and_then(|input| {
            let (device,buf) = input.ready.take()?;
            (device==self.device && buf.size()>=img_bytes as u64).then_some(buf)
        });
        #[cfg(feature="resource-audit")]
        let mut prepared:Option<AuditBuffer> = {let _=upload; None};
        #[cfg(not(feature = "resource-audit"))]
        let was_prepared = prepared.is_some();
        if prepared.is_none() && input_f32.is_none() && preview_in.is_none() { return None; }
        // Reject a consumed upload before owning a descriptor run. No
        // surface has been acquired yet, so this is not an interrupted
        // encoder and must not evict the previous submission's bindings.
        #[cfg(not(feature = "resource-audit"))]
        let uniforms = export_tiles::begin_uniforms(&self.device);
        let buf_a = if replay {
            make_img_buf("img_a")
        } else if prepared.is_some() && mappable {
            let buffer = prepared.take()?;
            #[cfg(not(feature = "resource-audit"))]
            export_tiles::track_upload(&self.device, &buffer, upload.is_some_and(|v| v.file_primary));
            buffer
        } else if prepared.is_some() {
            make_img_buf("img_a")
        } else if mappable {
            let map_size = (img_bytes as u64).next_multiple_of(wgpu::MAP_ALIGNMENT);
            let desc = wgpu::BufferDescriptor {
                label: Some("img_a"),
                size: map_size,
                usage: wgpu::BufferUsages::STORAGE
                    | wgpu::BufferUsages::COPY_DST
                    | wgpu::BufferUsages::COPY_SRC
                    | wgpu::BufferUsages::MAP_WRITE,
                mapped_at_creation: false,
            };
            #[cfg(not(feature = "resource-audit"))]
            let recycled = (pool || upload.is_some())
                .then(|| export_tiles::acquire(&self.device, TileSlot::Input, &desc));
            #[cfg(feature = "resource-audit")]
            let recycled: Option<AuditBuffer> = None;
            if let Some(buf) = recycled {
                let slice = buf.slice(..map_size);
                let (tx, rx) = std::sync::mpsc::channel();
                slice.map_async(wgpu::MapMode::Write, move |r| { let _ = tx.send(r); });
                self.await_maps(&rx, 1);
                {
                    let mut mapped = slice.get_mapped_range_mut();
                    if let Some(tile) = preview_in {
                        tile.write_upload(&mut mapped[..img_bytes]);
                    } else {
                        mapped[..img_bytes].copy_from_slice(bytemuck::cast_slice(input_f32.as_deref()?));
                    }
                }
                buf.unmap();
                buf
            } else {
                let buf = self.device.census_create_buffer(&wgpu::BufferDescriptor {
                    mapped_at_creation: true,
                    ..desc
                });
                {
                    let mut mapped = buf.slice(..).get_mapped_range_mut();
                    if let Some(tile) = preview_in {
                        tile.write_upload(&mut mapped[..img_bytes]);
                    } else {
                        mapped[..img_bytes].copy_from_slice(bytemuck::cast_slice(input_f32.as_deref()?));
                    }
                }
                buf.unmap();
                buf
            }
        } else {
            let buf = make_img_buf("img_a");
            if let Some(tile) = preview_in {
                self.queue.write_preview_tile(&buf, tile)?;
            } else {
                self.queue.census_write_buffer(&buf, 0, bytemuck::cast_slice(input_f32.as_deref()?));
            }
            buf
        };
        // The upload is complete: release the CPU-side input copy now (f64
        // mode converted an n*12-byte staging Vec) instead of holding it for
        // the whole chain. A borrowed f32 export input is unaffected.
        drop(input_f32);
        let upload_ms = upload_start.elapsed().as_secs_f64()*1000.;

        // buf_b holds the final RGB. With MAPPABLE_PRIMARY_BUFFERS we add
        // MAP_READ so it can be mapped directly for a zero-copy readback,
        // skipping the slow Private→Shared blit on unified memory.
        let prepare_at = std::time::Instant::now();
        let buf_b = {
            let mut usage = wgpu::BufferUsages::STORAGE
                | wgpu::BufferUsages::COPY_DST
                | wgpu::BufferUsages::COPY_SRC;
            if mappable {
                usage |= wgpu::BufferUsages::MAP_READ;
            }
            let raw_b_size = img_bytes as u64 + if mappable { capture_bytes } else { 0 };
            let b_size = if mappable && !cfg!(feature = "resource-audit") {
                raw_b_size.next_multiple_of(wgpu::MAP_ALIGNMENT)
            } else {
                raw_b_size
            };
            let desc = wgpu::BufferDescriptor {
                label: Some("img_b"),
                size: b_size,
                usage,
                mapped_at_creation: false,
            };
            #[cfg(not(feature = "resource-audit"))]
            let recycled = (pool || upload.is_some()).then(|| export_tiles::acquire(&self.device, TileSlot::Output, &desc));
            #[cfg(feature = "resource-audit")]
            let recycled: Option<AuditBuffer> = None;
            recycled.unwrap_or_else(|| self.device.census_create_buffer(&desc))
        };

        Self::add_tile_ms(0, prepare_at);
        // Only immutable profile/curve data belongs here. Never retain pixels.
        let upload_profile = |label: &str, bytes: &[u8]| {
            self.device
                .census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some(label),
                    contents: bytes,
                    usage: wgpu::BufferUsages::STORAGE,
                })
        };
        let mk_storage = |label: &'static str, bytes: &[u8]| {
            self.tables.upload_profile(p.prepared_tables, label, bytes, || upload_profile(label, bytes))
        };
        let mk_uniform = |label: &'static str, bytes: &[u8]| {
            if matches!(label, "film_density_pack_region" | "pack_density_region" |
                "export_log_pack_params" | "export_scatter_pack_params" | "export_readback_box") {
                return self.device.tile_uniform(&self.queue, label, bytes);
            }
            self.device
                .tile_constant(&wgpu::util::BufferInitDescriptor {
                    label: Some(label),
                    contents: bytes,
                    usage: wgpu::BufferUsages::UNIFORM,
                })
        };

        // Spectral dye-density data for the scanning pass. For scan_film we
        // scan the developed film directly, so feed the film's spectral
        // densities; otherwise the print's. (print_spectral uses
        // sensitivity, not these — this buffer feeds only scan_spectral.)
        let (scan_cd_src, scan_bd_src): (&[[f64; 3]], &[f64]) = if p.scan_film {
            (film_channel_density, film_base_density)
        } else {
            (print_channel_density, print_base_density)
        };
        // ── Param structs ────────────────────────────────────────────────
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct DensityParams {
            width: u32,
            height: u32,
            k: u32,
            uniform_grid: u32,
            gamma_inv: [f32; 3],
            _pad: f32,
        }
        let log_core_window = match partial {
            Some(ExportReadback::Log(core))
                if !cfg!(feature = "resource-audit")
                    && upload.is_some()
                    && p.start_at == crate::ChainStart::Rgb
                    && stop == crate::ChainStop::FilmLog
                    && p.camera_lens_blur_px.is_none()
                    && p.halation.as_ref().is_some_and(|h| h.back_reflection.is_none()) =>
            {
                Some(core)
            }
            _ => None,
        };
        let export_compact_window = compact
            .filter(|_| {
                !cfg!(feature = "resource-audit")
                    && upload.is_some()
                    && capture.is_none()
                    && p.multiscale_origin.is_some()
                    && p.start_at == crate::ChainStart::Rgb
                    && p.camera_lens_blur_px.is_none()
                    && p.halation
                        .as_ref()
                        .is_some_and(|h| h.back_reflection.is_none() && h.export_optics)
            })
            .and_then(|finish| OriginalBounceGrid::window(p, finish));
        let expansion = compact.filter(|_| original_batches
            && p.halation.as_ref().is_some_and(|h| h.export_optics))
            .and_then(|finish| OriginalBounceGrid::window(p, finish))
            .or(log_core_window)
            .or(export_compact_window);
        // The resource audit uses whole-buffer ownership wrappers.
        let span = expansion.filter(|_| !cfg!(feature = "resource-audit")
                && (upload.is_some() || preview_out.as_deref().is_some_and(|out| !out.original_proof)))
            .and_then(|window| OriginalPointSpan::plan(
                [image.width, image.height], window,
                self.device.limits().min_storage_buffer_offset_alignment,
            )).unwrap_or(OriginalPointSpan { first: 0, count: n_pixels });
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct PrintParams {
            width: u32,
            height: u32,
            n_wavelengths: u32,
            normalization_factor: f32,
            preflash: [f32; 3],
            _pad: f32,
            media: [f32; 4], // x=omitted film, y=fixed paper gray log exposure
            paper_gain: [f32; 4],
        }
        // The enlarger sequence (log→linear, diffusion mix, linear→log) runs
        // when an enlarger diffusion is planned (whole-frame chain), when a
        // precomputed scattered field is mixed in (banded chain), or when the
        // chain stops at the enlarger input (PrintLinear pre-pass tap).
        let has_enlarger_diffusion = runs_finish && (p.enlarger_diffusion.is_some()
            || p.enlarger_scattered.is_some()
            || stop == crate::ChainStop::PrintLinear);
        // The digital bridge has already applied print exposure before adding
        // preflash. Do not multiply that preflash again in the diffusion bridge.
        let print_exposure_scale = if omitted_film {1.0}else{p.print_exposure_scale as f32};
        let print_norm_for_shader = if omitted_film {p.print_exposure_scale as f32}
        else if has_enlarger_diffusion && print_exposure_scale != 0.0 {
            (print_normalization_factor / p.print_exposure_scale) as f32
        } else {
            print_normalization_factor as f32
        };
        let print_params = PrintParams {
            width: cw,
            height: ch,
            n_wavelengths: film_channel_density.len() as u32,
            normalization_factor: print_norm_for_shader,
            preflash: [preflash[0] as f32, preflash[1] as f32, preflash[2] as f32],
            _pad: 0.0,
            media: p.neutral_media.as_ref().filter(|m|m.film_omitted).map_or([0.;4],|m|[1.,m.paper_gray_log as f32,m.paper_log_min as f32,m.paper_log_max as f32]),
            paper_gain: p.neutral_media.as_ref().map_or([1.,1.,1.,0.],|m|[m.paper_gain[0] as f32,m.paper_gain[1] as f32,m.paper_gain[2] as f32,0.]),
        };
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct ScanParams {
            width: u32,
            height: u32,
            n_wavelengths: u32,
            normalization: f32,
            col0: [f32; 4],
            col1: [f32; 4],
            col2: [f32; 4],
            bw: [f32; 4],
            media: [f32; 4], // x: 0 spectral, 1 logRGB, 2 negative density
            negative_min: [f32; 4],
            negative_range: [f32; 4],
            negative_gamma: [f32; 4],
        }
        let s = scan_xyz_to_rgb;
        // B&W/slide luminance remap (m, q); z=1 enables it in the shader.
        // w=1 skips the shader's [0,1] clamp — required when the gamut
        // compression pass follows (it needs the out-of-gamut values), and
        // also when gamut is deferred to the CPU on the export path.
        // Preserve out-of-range light through glare/optics even when gamut
        // compression is disabled. The final post-scan stage owns clipping.
        let skip_clamp = 1.0;
        let bw = match p.bw_xyz_remap {
            Some((m, q)) => [m as f32, q as f32, 1.0, skip_clamp],
            None => [1.0, 0.0, 0.0, skip_clamp],
        };
        let scan_params = ScanParams {
            width: cw,
            height: ch,
            n_wavelengths: scan_cd_src.len() as u32,
            normalization: scan_normalization as f32,
            col0: [s[0][0] as f32, s[1][0] as f32, s[2][0] as f32, 0.0],
            col1: [s[0][1] as f32, s[1][1] as f32, s[2][1] as f32, 0.0],
            col2: [s[0][2] as f32, s[1][2] as f32, s[2][2] as f32, 0.0],
            bw,
            media: p.neutral_media.as_ref().map_or([0.;4],|m|[if m.film_omitted&&m.paper_omitted {1.}else if m.negative_readout {2.}else{0.},0.,0.,0.]),
            negative_min: p.neutral_media.as_ref().map_or([0.;4],|m|[m.negative_min[0] as f32,m.negative_min[1] as f32,m.negative_min[2] as f32,0.]),
            negative_range: p.neutral_media.as_ref().map_or([1.;4],|m|[m.negative_range[0] as f32,m.negative_range[1] as f32,m.negative_range[2] as f32,1.]),
            negative_gamma: p.neutral_media.as_ref().map_or([1.;4],|m|[m.negative_gamma[0] as f32,m.negative_gamma[1] as f32,m.negative_gamma[2] as f32,1.]),
        };
        // ── Pre-compile pipelines (cached after first call) ──────────────
        // Each shader's bindings layout is fixed and known here.
        // Prefix taps and density replays must not prepare tables or bind
        // pixels for stages they never encode. Keep the reference ownership
        // path in audit builds, including the unused immutable tables.
        let audit = cfg!(feature = "resource-audit");
        let fuse_log_pack = !audit
            && runs_front
            && past_front
            && stop == crate::ChainStop::FilmLog
            && matches!(partial, Some(ExportReadback::Log(_)))
            && p.halation.as_ref().is_none_or(|h| h.back_reflection.is_none());
        let fuse_scatter_pack = !audit
            && runs_front
            && past_front
            && stop == crate::ChainStop::ScatteredRaw
            && matches!(partial, Some(ExportReadback::Log(_)))
            && p.halation.as_ref().is_some_and(|h| h.scatter_amount > 0.0);
        let film_curve = audit || (runs_density && !omitted_film);
        let print_curve = audit || (past_print && !p.scan_film);
        let log_pass = audit
            || (!fuse_log_pack && runs_front && past_front && stop != crate::ChainStop::ScatteredRaw)
            || p.start_at == crate::ChainStart::PostHalationRaw;
        let density_pipe = (film_curve || print_curve).then(|| self.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        ));
        // ── Build bind groups (per dispatch, but no buffer creation) ─────
        let workgroup_size = POINT_WORKGROUP_SIZE;

        // A single precomputed camera mix can consume raw exposure in
        // registers. Preserve standalone highlight, lens, preview and audit
        // paths and all caller-visible stage checkpoints.
        let fused_camera = !audit && runs_front && past_front && p.stage_batched
            && image.width.max(image.height).div_ceil(16) <= self.device.limits().max_compute_workgroups_per_dimension
            && upload.is_some() && boost.is_none() && p.multiscale_origin.is_some()
            && p.diffusion_scattered.is_some() && p.diffusion.is_none()
            && p.camera_lens_blur_px.is_none()
            && matches!(p.front, crate::FrontPass::Hanatos2025 { .. });
        let (front_state, fused_headroom) = if fused_camera {
            use wgpu::BufferBindingType::{Storage, Uniform};
            let read = Storage { read_only: true };
            let pipe = self.cached_entry("field_mix",
                include_str!("../../spektrafilm-shaders/wgsl/hanatos2025_rgb_to_raw.wgsl"),
                &[Uniform, read, read, Storage { read_only: false }, Uniform, read]);
            let kernel = front::FrontKernel::new_hanatos_for_pipeline(self, &p.front, pipe, p.prepared_tables)?;
            (Some((kernel, None)), false)
        } else if runs_front {
            let fused = boost.and_then(|hp| front::FrontKernel::new_with_headroom(self, &p.front, hp, p.prepared_tables));
            let is_fused = fused.is_some();
            let kernel = fused.unwrap_or_else(|| front::FrontKernel::new(self, &p.front, p.prepared_tables));
            let group = kernel.bind(self, [image.width, image.height], &buf_a, &buf_b);
            (Some((kernel, Some(group))), is_fused)
        } else {
            (None, false)
        };
        // After the front pass: log10 + density curve interp into normalized
        // film curves. The front pass outputs raw (not log_raw), so a small
        // log10 shader transforms buf_b in-place, then density_curve_interp
        // reads buf_b → buf_a.

        let direct_log = !audit && (spatial_preview || upload.is_some())
            && p.start_at == crate::ChainStart::PostHalationRaw
            && span.first == 0 && span.count == n_pixels;
        let make_bg_log10 = || {
            let bindings = [
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: false },
                wgpu::BufferBindingType::Storage { read_only: true },
            ];
            let count = if direct_log { 3 } else { 2 };
            let pipe = self.cached_entry(if direct_log { "from_raw" } else { "main" },
                include_str!("../../spektrafilm-shaders/wgsl/log10_inplace.wgsl"),
                &bindings[..count]);
            #[repr(C)]
            #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
            struct Log10Params {
                // WGSL struct: `n: u32 + _pad: vec3<u32>`. vec3 has 16-byte alignment,
                // so the struct is 32 bytes total. We pad on the Rust side accordingly.
                n_pixels: u32,
                _pad: [u32; 7],
            }
            let log10_params_buf = mk_uniform(
                "log10_params",
                bytemuck::bytes_of(&Log10Params {
                    n_pixels: span.count,
                    _pad: [0; 7],
                }),
            );
            let entries = [
                AuditBindGroupEntry { binding: 0, resource: log10_params_buf.as_entire_binding() },
                span.entry(1, &buf_b),
                span.entry(2, &buf_a),
            ];
            let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some("bg_log10"), layout: &pipe.layout, entries: &entries[..count],
            });
            // Return both the buffer (to keep it alive) and the bind group.
            (pipe, bg, log10_params_buf)
        };
        let mut bg_log10 = (audit && log_pass).then(&make_bg_log10);

        let film_bindings = if film_curve {
            // Filming density curves — already normalized by caller.
            // Key on the raw f64 bytes so cache hits skip f64→f32 Vec allocations.
            let film_log_exp_buf = self.tables.upload_profile(
                p.prepared_tables, "film_log_exp",
                bytemuck::cast_slice(film_log_exposure),
                || {
                    let v: Vec<f32> = film_log_exposure.iter().map(|&x| x as f32).collect();
                    upload_profile("film_log_exp", bytemuck::cast_slice(&v))
                },
            );
            let film_curves_buf = self.tables.upload_profile(
                p.prepared_tables, "film_curves",
                bytemuck::cast_slice(film_density_curves_normalized),
                || {
                    let v: Vec<f32> = film_density_curves_normalized
                        .iter()
                        .flat_map(|r| r.iter().map(|&x| if x.is_nan() { 0.0 } else { x as f32 }))
                        .collect();
                    upload_profile("film_curves", bytemuck::cast_slice(&v))
                },
            );

            // density_curve_interp only uses width * height as its linear bound.
            let (film_width, film_height) = if span.count == n_pixels {
                (image.width, image.height)
            } else { (span.count, 1) };
            let film_density_params = DensityParams {
                width: film_width,
                height: film_height,
                k: film_log_exposure.len() as u32,
                uniform_grid: if crate::PreparedGpuTables::uniform(p.prepared_tables, film_log_exposure) { 1 } else { 0 },
                gamma_inv: [(1.0 / film_gamma) as f32; 3],
                _pad: 0.0,
            };
            let film_density_params_buf =
                mk_uniform("film_dens_params", bytemuck::bytes_of(&film_density_params));

            Some((film_density_params_buf, film_log_exp_buf, film_curves_buf))
        } else { None };
        let print_bindings = if print_curve {
            // Print density curves (RAW, no normalization for print path).
            let print_log_exp_buf = self.tables.upload_profile(
                p.prepared_tables, "print_log_exp",
                bytemuck::cast_slice(print_log_exposure),
                || {
                    let v: Vec<f32> = print_log_exposure.iter().map(|&x| x as f32).collect();
                    upload_profile("print_log_exp", bytemuck::cast_slice(&v))
                },
            );
            let print_curves_buf = self.tables.upload_profile(
                p.prepared_tables, "print_curves",
                bytemuck::cast_slice(print_density_curves),
                || {
                    let v: Vec<f32> = print_density_curves
                        .iter()
                        .flat_map(|r| r.iter().map(|&x| if x.is_nan() { 0.0 } else { x as f32 }))
                        .collect();
                    upload_profile("print_curves", bytemuck::cast_slice(&v))
                },
            );

            Some((print_log_exp_buf, print_curves_buf, u32::from(crate::PreparedGpuTables::uniform(p.prepared_tables, print_log_exposure))))
        } else { None };
        // Fused print/scan consumes the two profile tables directly. Keep
        // the audit path eager so it still accounts for the same owners.
        let make_print_density = |(print_log_exp_buf, print_curves_buf, uniform_grid):
                                  &(AuditBuffer, AuditBuffer, u32)| {
            let print_density_params = DensityParams {
                width: cw,
                height: ch,
                k: print_log_exposure.len() as u32,
                uniform_grid: *uniform_grid,
                gamma_inv: [(1.0 / print_gamma) as f32; 3],
                _pad: 0.0,
            };
            let print_density_params_buf = mk_uniform(
                "print_dens_params",
                bytemuck::bytes_of(&print_density_params),
            );

            let bg_density_print = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some("bg_density_print"),
                layout: &density_pipe.as_ref().expect("print density pipeline").layout,
                entries: &[
                    AuditBindGroupEntry {
                        binding: 0,
                        resource: print_density_params_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 1,
                        resource: buf_b.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 2,
                        resource: print_log_exp_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 3,
                        resource: print_curves_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 4,
                        resource: buf_a.as_entire_binding(),
                    },
                ],
            });
            (bg_density_print, print_density_params_buf)
        };
        let mut print_density = print_bindings.as_ref().filter(|_| audit).map(&make_print_density);
        // Readback buffer (for the final image only) — only needed when we
        // can't map buf_b directly. Skipping it on the mappable path also
        // avoids allocating a second full-image buffer per frame.
        // QUICK combines its two cache planes and the output in a single
        // mapping. All other callers retain the direct map when available.
        let make_phase_readback = || (!mappable || quick_bytes > 0).then(|| {
            let raw_size = final_bytes as u64 + capture_bytes + quick_bytes;
            let size = if cfg!(feature = "resource-audit") {
                raw_size
            } else {
                raw_size.next_multiple_of(wgpu::MAP_ALIGNMENT)
            };
            self.device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some("readback"),
                size,
                usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            })
        });
        let mut readback = if p.stage_batched { None } else { make_phase_readback() };

        // ── Halation auxiliary buffers + bind groups (only if active) ────
        // Preview allocates up-front; controlled chains allocate at first use. The two ping-pong
        // buffers `buf_a` / `buf_b` are reused as blur input/mid; the new
        // `buf_c` and `buf_d` hold the scatter outputs and the halation
        // accumulator. None of this is touched when `p.halation` is `None`.
        // Changing the export tile plan must not change the halation model.
        // A tiny exposure difference can change an individual grain count.
        // Keep export fence coalescing local to the log pass.
        let log_tile = matches!(partial, Some(ExportReadback::Log(_)))
            && stop == crate::ChainStop::FilmLog;
        // ScatteredRaw feeds a separate physical back-reflection pass. Its
        // partial parameters do not carry the physical kernels yet.
        // The original-grid session opts in explicitly. Keep its optical
        // model independent of compact-finish eligibility and tile shape.
        let export_optics = matches!(stop, crate::ChainStop::FilmLog
                | crate::ChainStop::Full | crate::ChainStop::PrintLinear)
            && p.multiscale_origin.is_some() && (p.image.is_f32() || original_region)
            && p.start_at == crate::ChainStart::Rgb && p.camera_lens_blur_px.is_none()
            && p.halation.as_ref().is_some_and(|h| h.back_reflection.is_none()
                && (log_tile || h.export_optics));
        let preview_batches = if large_original {
            preview_tiles::Batches::for_original_finish(p, cw * ch)
        } else if preview_readback {
            preview_tiles::Batches::for_tile(p, n_pixels)
        } else { preview_tiles::Batches::default() };
        let bounce_grid = compact.filter(|_| original_batches)
            .and_then(|finish| OriginalBounceGrid::plan(p, finish));
        let fast_prefix = log_tile && export_optics && p.diffusion.is_none();
        let fast_finish = p.stage_batched && p.multiscale_origin.is_some()
            && (p.image.is_f32()
                || (matches!(p.image, crate::ChainImage::Preview(_)) && cw * ch <= 1024 * 1024))
            && stop == crate::ChainStop::Full
            && (p.start_at == crate::ChainStart::FilmLog
                || (p.start_at == crate::ChainStart::Rgb && upload.is_some() && !cfg!(feature = "resource-audit")))
            && (if p.defer_gamut_to_cpu {upload.is_some()}
                else {p.gamut.as_ref().is_none_or(|g| g.mode == 3)})
            && p.enlarger_diffusion.is_none() && p.enlarger_scattered.is_none()
            && p.glare.is_none() && p.neutral_media.is_none()
            && p.scanner_lens_blur_px.is_none() && p.unsharp.is_none()
            && (p.scan_film || p.print_grid.is_some()) && p.scan_grid.is_some();
        let export_scatter_mix = upload.is_some() && !cfg!(feature = "resource-audit")
            && p.stage_batched && stop == crate::ChainStop::ScatteredRaw
            && p.diffusion.is_none() && p.camera_lens_blur_px.is_none();
        let export_temp_pool = upload.is_some() && p.stage_batched && (fast_finish || export_scatter_mix);
        let make_phase_halation_state = |defer_log| if runs_front && past_front {
            p.halation.as_ref().map(|hp| {
                let fuse_log = !audit
                    && !fuse_log_pack
                    && stop != crate::ChainStop::ScatteredRaw
                    && hp.back_reflection.is_none();
                build_halation_state(
                    &self.device,
                    hp,
                    image.width,
                    image.height,
                    &buf_a,
                    &buf_b,
                    self,
                    p.multiscale_origin, export_optics,
                    phase_pool || export_temp_pool || (fast_prefix && upload.is_some() && p.stage_batched),
                    bounce_grid, original_batches, expansion, span,
                    fuse_log,
                    fuse_log_pack,
                    defer_log,
                )
            })
        } else {
            None
        };
        let mut halation_state = if p.stage_batched { None } else { make_phase_halation_state(false) };

        // ── Highlight boost state ────────────────────────────────────────
        // Runs on raw film exposure immediately after the front pass (skipped
        // when fused directly into hanatos_headroom_fused).
        let highlight_state = boost.filter(|_| !fused_headroom).map(|hp| {
            build_highlight_boost_state(&self.device, hp, n_pixels, &buf_b, self)
        });

        // ── Camera diffusion filter state ────────────────────────────────
        // Applied on the raw film exposure (buf_b) right after hanatos and
        // before halation, matching the CPU filming order. Owns its own
        // downsampled scratch buffers. Whole-frame plan form — the banded
        // chain mixes a precomputed scattered field instead (below), and the
        // pre-pass stop modes never build either.
        let make_phase_diffusion_state = || p.diffusion.as_ref().filter(|_| runs_front && past_front).map(|plan| {
            build_diffusion_state(&self.device, plan, image.width, image.height, &buf_b, self)
        });
        let mut diffusion_state = if p.stage_batched { None } else { make_phase_diffusion_state() };
        // Banded-chain camera diffusion: precomputed whole-frame scattered
        // field, upsampled+mixed into buf_b at the same chain point.
        let mix_pool = (pool || upload.is_some()) && p.stage_batched;
        let make_phase_cam_mix_state = || p.diffusion_scattered.as_ref().filter(|_| runs_front && past_front).map(|sc| {
            build_diffusion_mix_state(
                &self.device,
                &self.queue,
                sc,
                image.width,
                image.height,
                &buf_b,
                self,
                mix_pool, false,
                front_state.as_ref().filter(|_| fused_camera).map(|(front, _)| (front, &buf_a)),
            )
        });
        let mut cam_mix_state = if p.stage_batched && !fused_camera { None } else { make_phase_cam_mix_state() };

        let make_phase_camera_lens_blur_state = || if runs_front && past_front {
            p.camera_lens_blur_px.and_then(|sigma| {
                (sigma > 0.0).then(|| {
                    build_simple_blur_state(
                        &self.device,
                        sigma,
                        image.width,
                        image.height,
                        &buf_b,
                        &buf_a,
                        "camera_lens",
                        self,
                    )
                })
            })
        } else {
            None
        };
        let mut camera_lens_blur_state = if p.stage_batched { None } else { make_phase_camera_lens_blur_state() };

        // ── Unsharp mask state ───────────────────────────────────────────
        // Last pass before readback. Blurs buf_b → buf_c (via buf_a mid),
        // then combines: buf_b_out = (1+amount)*buf_b - amount*buf_c.
        // Since the combine writes back to buf_b in-place we need to
        // route via a temporary buffer to satisfy wgpu aliasing rules.
        let unsharp_state = if past_print && !p.defer_gamut_to_cpu {
            p.unsharp.as_ref().map(|up| {
                build_unsharp_state(
                    &self.device,
                    up,
                    image.width,
                    image.height,
                    &buf_a,
                    &buf_b,
                    self,
                )
            })
        } else {
            None
        };

        let scanner_lens_blur_state = if past_print && !p.defer_gamut_to_cpu {
            p.scanner_lens_blur_px.and_then(|sigma| {
                (sigma > 0.0).then(|| {
                    build_simple_blur_state(
                        &self.device,
                        sigma,
                        image.width,
                        image.height,
                        &buf_b,
                        &buf_a,
                        "scanner_lens",
                        self,
                    )
                })
            })
        } else {
            None
        };

        // Fuse final clamp + optional sRGB OETF directly into gamut_compress
        // whenever no spatial pass (scanner lens blur / unsharp) follows gamut.
        let fuse_gamut_post_scan = !cfg!(feature = "resource-audit")
            && past_print
            && !p.defer_gamut_to_cpu
            && p.gamut.is_some()
            && scanner_lens_blur_state.is_none()
            && unsharp_state.is_none();
        let gamut_post_scan_mode = if fuse_gamut_post_scan {
            if p.output_cctf_encoding { 2u32 } else { 1u32 }
        } else {
            0u32
        };

        // ── Output gamut compression state ───────────────────────────────
        // Single per-pixel dispatch in place on buf_b, after glare and
        // before unsharp (the CPU scanning order). The C_max table is
        // baked once at pipeline construction; only the upload happens here.
        // Skipped on the export path (`defer_gamut_to_cpu`) — the caller runs
        // the exact f64 CPU gamut compressor after readback instead.
        let gamut_state = if past_print && !p.defer_gamut_to_cpu {
            p.gamut
                .as_ref()
                .map(|gp| build_gamut_state(&self.device, gp, &buf_b, cw * ch, gamut_post_scan_mode, self, p.prepared_tables))
        } else {
            None
        };

        // ── Glare state ──────────────────────────────────────────────────
        // Applied in place on buf_b (the scan_spectral output) just before
        // readback. Generates per-pixel lognormal noise into a scratch
        // buffer, optionally blurs it, then adds `g * rgb_offset[c]` to
        // the image. Uses buf_a (free after scan_spectral consumed
        // density_cmy) and one fresh scratch buffer.
        let glare_state = if past_print {
            p.glare.as_ref().map(|gp| {
                build_glare_state(
                    &self.device,
                    gp,
                    image.width,
                    image.height,
                    &buf_a,
                    &buf_b,
                    self,
                )
            })
        } else {
            None
        };

        // ── DIR couplers state ────────────────────────────────────────────
        // Constructed at the DIR boundary in controlled chains. Reads buf_a
        // (density_cmy from film density curve) and buf_b (log_raw),
        // produces a corrected buf_a via re-interpolation of
        // `density_curves_0` against `log_raw - correction`. Uses three
        // owned scratch buffers (correction, mid, accumulator). buf_a is
        // reused as blur mid since density_cmy is no longer needed once
        // the matmul has consumed it (the final density_curve_interp
        // overwrites buf_a anyway).
        // A density tap can request pixels outside the final crop. In that
        // case preserve the full corrected plane, including its halo.
        let dir_window = compact.map(|r| r.window)
            .filter(|&[x, y, w, h]| u16::try_from(x).is_ok() && u16::try_from(y).is_ok() &&
                capture.as_deref().is_none_or(|tap| tap.samples.iter().all(|s|
                    s.x >= x && s.x < x + w && s.y >= y && s.y < y + h)))
            .unwrap_or([0, 0, image.width, image.height]);
        // When finish_dir covers the exact compact window, write packed [cw x ch]
        // directly into buf_a and eliminate both PACK_DENSITY and the buf_b→buf_a copy.
        let dir_packed = !cfg!(feature = "resource-audit")
            && runs_density
            && runs_finish
            && p.dir_couplers.is_some()
            && compact.is_some()
            && quick_bytes == 0
            && dir_window == [ox, oy, cw, ch]
            && (ox != 0 || oy != 0 || cw != image.width);
        let fuse_dir_density = !audit
            && runs_density
            && p.dir_couplers.is_some()
            && !omitted_film
            && quick_bytes == 0
            && film_bindings.is_some();
        let dir_log_in_a = fuse_dir_density
            && p.start_at == crate::ChainStart::FilmLog
            && dir_packed;
        let film_density_packed = !audit
            && runs_density
            && runs_finish
            && p.start_at == crate::ChainStart::FilmLog
            && p.dir_couplers.is_none()
            && !omitted_film
            && quick_bytes == 0
            && capture_bytes == 0
            && compact.is_some()
            && (ox != 0 || oy != 0 || cw != image.width)
            && film_bindings.is_some();
        // The three packers write B unless the DIR log already lived
        // there. Grain can consume that compact density directly and write
        // A, including when the pre-grain capture reads the same B.
        let grain_from_b = !audit && runs_finish && !replay && p.grain.is_some()
            && neutral_grain_reference.is_none() && quick_bytes == 0
            && compact.is_some() && (ox != 0 || oy != 0 || cw != image.width)
            && (!dir_packed || dir_log_in_a);

        let export_join_grain = fast_finish && !replay
            && p.grain.as_ref().is_none_or(|g| {
                g.microstructure.is_none() && (0.0..=1.5).contains(&g.grain_blur)
                    && g.n_sub_layers <= 4 && g.sublayers.as_ref().is_none_or(|sl| sl.n_points <= 256)
            });
        let join_grain = (preview_batches.grain_to_tail || export_join_grain) && !replay;
        let grain_limit = self.device.limits().max_compute_workgroups_per_dimension;
        // A negative capture must observe the fully blurred density. With
        // scratch-only input, invert the A/B roles in grain: point grain
        // writes B, H writes A, then the first lookup reads A and writes B.
        let fuse_lookups = !audit;
        #[cfg(test)]
        let fuse_lookups = fuse_lookups && !SEPARATE_LOOKUPS.with(std::cell::Cell::get);
        let fuse_grain_v = fuse_lookups && join_grain && p.stage_batched && runs_finish && past_print
            && (p.scan_film || p.print_grid.is_some()) && p.scan_grid.is_some()
            && p.neutral_media.is_none() && !has_enlarger_diffusion && quick_bytes == 0
            && preview.as_ref().is_none_or(|tile| tile.scratch_only())
            && cw.div_ceil(16).max(ch.div_ceil(8)) <= grain_limit
            && p.grain.as_ref().is_some_and(|g| g.microstructure.is_none() && g.grain_blur > 0.
                && g.grain_blur <= 1.5 && fir_blur_radius(g.grain_blur.max(0.01)) <= 7);
        // ── Grain state ──────────────────────────────────────────────────
        // Applied in place on buf_a (density_cmy) after DIR couplers,
        // before print_spectral. Optionally followed by a Gaussian
        // post-blur (uses buf_b as mid, since log_raw_corrected in buf_b
        // is no longer needed after DIR's final density_curve_0).
        let make_phase_grain_state = || if runs_finish && !replay {
            p.grain.as_ref().map(|gp| {
                build_grain_state(
                    &self.device,
                    gp,
                    [ox, oy, cw, ch],
                    if fuse_grain_v { &buf_b } else { &buf_a },
                    if fuse_grain_v { &buf_a } else { &buf_b },
                    grain_from_b ^ fuse_grain_v,
                    fuse_grain_v.then(|| compact.map_or([0, 0, cw, ch], |r| r.core)),
                    p.prepared_tables,
                    self,
                )
            })
        } else {
            None
        };
        let mut grain_state = if p.stage_batched { None } else { make_phase_grain_state() };
        let make_phase_neutral_grain_state = || if runs_finish && !replay {
            neutral_grain_reference.as_ref().map(|reference| build_neutral_grain_state(
                &self.device, reference, image.width, image.height, &buf_a, self))
        } else { None };
        // Extra 12 B/pixel, included by caller admission; retire at the grain
        // fence together with all bind groups retaining the original copy.
        let mut neutral_grain_state = if p.stage_batched { None } else { make_phase_neutral_grain_state() };

        // No log tap or omitted-film bridge may observe a raw plane. The
        // audited/reference paths retain the standalone passes for comparison.
        let fuse_density_log = fuse_lookups && runs_front && film_curve && quick_bytes == 0
            && p.stage_batched && !film_density_packed && (fuse_dir_density || p.dir_couplers.is_none())
            && p.halation.as_ref().is_none_or(|h| h.back_reflection.is_none());
        let bg_density_film = (audit || (film_curve && !fuse_density_log && !fuse_dir_density && !film_density_packed))
            .then(|| {
                let (film_density_params_buf, film_log_exp_buf, film_curves_buf) =
                    film_bindings.as_ref()?;
                Some(self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some("bg_density_film"),
                    layout: &density_pipe.as_ref()?.layout,
                    entries: &[
                        AuditBindGroupEntry {
                            binding: 0,
                            resource: film_density_params_buf.as_entire_binding(),
                        },
                        span.entry(1, &buf_b), // log_raw
                        AuditBindGroupEntry {
                            binding: 2,
                            resource: film_log_exp_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 3,
                            resource: film_curves_buf.as_entire_binding(),
                        },
                        span.entry(4, &buf_a), // density_cmy
                    ],
                }))
            })
            .flatten();
        let make_phase_dir_state = |exposure| if runs_density {
            let fused_film_curve = fuse_dir_density.then(|| {
                let (params_buf, log_exp_buf, curves_buf) =
                    film_bindings.as_ref().expect("film_bindings present");
                (params_buf, log_exp_buf, curves_buf)
            });
            p.dir_couplers.as_ref().map(|dp| {
                build_dir_state(
                    &self.device,
                    dp,
                    dir_window, span,
                    image.width,
                    image.height,
                    &buf_a,
                    &buf_b,
                    self,
                    p.multiscale_origin, phase_pool || export_temp_pool,
                    original_batches,
                    dir_packed,
                    fused_film_curve,
                    dir_log_in_a,
                    p.prepared_tables,
                    exposure,
                )
            })
        } else {
            None
        };
        let mut dir_state = if p.stage_batched { None } else { make_phase_dir_state(DirExposure::Log) };

        // The enlarger log→linear conversion is needed whenever the chain
        // reaches the enlarger-diffusion input point — including the
        // PrintLinear pre-pass tap, which stops right after it.
        let enlarger_log_to_linear_state = if has_enlarger_diffusion {
            Some(build_log_to_linear_state(&self.device, n_pixels, print_exposure_scale, &buf_b, self))
        } else {
            None
        };
        let make_phase_enlarger_diffusion_state = || p.enlarger_diffusion.as_ref().filter(|_| enlarger_mix).map(|plan| {
            build_diffusion_state(&self.device, plan, image.width, image.height, &buf_b, self)
        });
        let mut enlarger_diffusion_state = if p.stage_batched { None } else { make_phase_enlarger_diffusion_state() };
        // Banded-chain enlarger diffusion: precomputed whole-frame scattered
        // field, upsampled+mixed into buf_b between log→linear and
        // linear→log.
        let make_phase_enl_mix_state = || p.enlarger_scattered.as_ref().filter(|_| enlarger_mix).map(|sc| {
            build_diffusion_mix_state(
                &self.device,
                &self.queue,
                sc,
                image.width,
                image.height,
                &buf_b,
                self,
                mix_pool, true, None,
            )
        });
        let mut enl_mix_state = if p.stage_batched { None } else { make_phase_enl_mix_state() };
        // linear→log runs only when the chain continues past the enlarger
        // mix (the PrintLinear pre-pass stops before it).
        let enlarger_linear_to_log_state = if enlarger_mix
            && (p.enlarger_diffusion.is_some() || p.enlarger_scattered.is_some())
        {
            Some(build_linear_to_log_state(&self.device, n_pixels, &buf_b, self))
        } else {
            None
        };
        // Skipped on the export path (`defer_gamut_to_cpu`) — the chain returns
        // unclamped linear RGB and the caller runs the f64 CPU gamut compressor
        // + post-scan encode after readback. Also skipped by the pre-pass
        // stop modes, which never reach the post-scan stage, or when fused into gamut.
        let post_scan_state = if p.defer_gamut_to_cpu || !past_print || fuse_gamut_post_scan {
            None
        } else {
            Some(build_post_scan_state(&self.device, cw * ch, p.output_cctf_encoding, &buf_b, self))
        };

        // Opt-in only, Full chains only. Caller reserves the explicit byte
        // bound without changing export geometry. Allocation/device failures
        // still follow the normal GPU failure path. No independent map exists.
        let capture_pool = pool || upload.is_some();
        let density_capture = capture.as_deref().filter(|_| capture_bytes > 0)
            .and_then(|request| DensityCaptureState::new(
                self, request, image.width, dir_packed.then_some([ox, oy, cw]),
                if dir_log_in_a && grain_from_b { &buf_b } else { &buf_a }, capture_pool,
            ));

        // Small preview retains the single-submission fast path. Large
        // whole or rectangular exports fence bounded batches without reading images back.
        let fence = p.stage_batched.then(|| {
            let desc = wgpu::BufferDescriptor {
                label: Some("resident_stage_completion"), size: 4,
                usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ,
                mapped_at_creation: false,
            };
            #[cfg(not(feature = "resource-audit"))]
            if phase_pool || upload.is_some() { return export_tiles::acquire(&self.device, TileSlot::Completion, &desc); }
            self.device.census_create_buffer(&desc)
        });
        let mut encoder = self.device.audit_create_command_encoder(&Default::default());
        if let Some(staging) = prepared.as_ref() {
            encoder.copy_buffer_to_buffer(staging,0,&buf_a,0,img_bytes as u64);
        }
        #[cfg(not(feature = "resource-audit"))]
        if let Some(density) = preview.as_ref().and_then(|t| t.replay.as_ref()) {
            // Always copy into writable scratch: the suffix overwrites buf_a.
            encoder.copy_buffer_to_buffer(density, 0, &buf_a, 0, img_bytes as u64);
        }
        let mut pending_grids = Vec::new();
        let mut batch_wait_ms = 0.0f32;
        let mut completed_batches = 0u32;
        // Skip an empty CameraOptics submit when no diffusion/lens-blur runs.
        // Preview readback and non-fast_prefix exports already fenced Front;
        // spatial_mix and fast_prefix (with highlight_state == None) leave only
        // a single bounded pointwise Front pass in the encoder, charged into
        // bounded_original_optics below before halation/density fences.
        let spatial_mix = spatial_preview && !cfg!(feature = "resource-audit")
            && p.diffusion.is_none() && p.camera_lens_blur_px.is_none();
        // The audit preview also finishes Front first. An empty camera
        // owns no upload or dispatch, so keep its unlocked cancellation
        // checkpoint without counting a fictitious submission.
        let empty_camera = (preview_readback
            || spatial_mix
            || (upload.is_some()
                && !cfg!(feature = "resource-audit")
                && (!fast_prefix || highlight_state.is_none())))
            && p.stage_batched
            && p.diffusion.is_none() && p.diffusion_scattered.is_none()
            && p.camera_lens_blur_px.is_none();
        // A strided input excludes external captures and quick taps. After
        // density or DIR completes there can be no outstanding encoder work
        // for a disabled pass unless packing or capturing a negative.
        let strided = preview_in.is_some() && p.stage_batched && !cfg!(feature = "resource-audit");
        let empty_dir = (strided || (upload.is_some() && fast_finish && !cfg!(feature = "resource-audit")))
            && runs_density && p.dir_couplers.is_none();
        let empty_grain = strided && runs_density && p.grain.is_none() && compact.is_none()
            && preview.as_ref().is_some_and(|tile| tile.scratch_only());
        #[cfg(not(feature = "resource-audit"))]
        let sized_preview = strided && phase_pool && !original_region && !replay
            && export_tiles::is_sized(&self.device);
        #[cfg(feature = "resource-audit")]
        let sized_preview = false;
        // Keep unlocked checkpoints even for coalesced stages. Only queue
        // pointwise camera work when no blur or highlight reduction remains.
        let extent = [image.width, image.height];
        let preview_joins = sized_preview && preview_batches.optics_to_density
            && p.halation.as_ref().and_then(|h| optical_join_work(extent, h, false, false))
                .is_some_and(|work| work <= 96 * 1024 * 1024);
        let join_front = preview_joins && empty_camera && highlight_state.is_none();
        let scatter_endpoint = stop == crate::ChainStop::ScatteredRaw;
        let camera_candidate = (export_scatter_mix || spatial_mix || (fast_prefix && upload.is_some()))
            && !cfg!(feature = "resource-audit") && p.stage_batched && mix_pool
            && highlight_state.is_none() && p.camera_lens_blur_px.is_none()
            && p.diffusion.is_none() && p.diffusion_scattered.is_some()
            && p.neutral_media.is_none();
        let camera_work = camera_candidate.then(|| p.halation.as_ref()
            .and_then(|h| optical_join_work(extent, h, fast_prefix, scatter_endpoint))).flatten();
        let join_camera = camera_work.is_some_and(|work| work <= 128 * 1024 * 1024);
        if upload.is_some() && (log_tile || scatter_endpoint) && p.diffusion_scattered.is_some() {
            tile_metrics::camera_decision(join_camera, camera_work.is_some() && !join_camera);
        }
        let join_density = std::cell::Cell::new(false);
        let mut finish_batch = |encoder: &mut AuditCommandEncoder, stage: ResidentStage| -> bool {
            let Some(fence) = fence.as_ref() else { return true; };
            // Front retires no owners. A bounded scatter mix can share
            // this submission. Preserve the outer camera checkpoint.
            if (fast_prefix || preview_batches.camera_mix || spatial_mix || export_scatter_mix) && stage == ResidentStage::Front { return true; }
            // A FilmLog-start tile has no front or halation owners to retire.
            // Submit density and DIR together, retaining the fence after DIR.
            // Rgb-start unsplit exports keep the FilmDensity fence so halation
            // completes before retiring Temp0/Temp1 into DIR.
            if fast_finish && stage == ResidentStage::FilmDensity && p.start_at == crate::ChainStart::FilmLog { return true; }
            // Scan already proved completion before retiring enlarger owners.
            // With no glare dispatch, preserve the unlocked cancellation checkpoint
            // below without an empty GPU submit/map or a fictitious progress stage.
            let skip_empty = (stage == ResidentStage::Glare && glare_state.is_none() && !RETAIN_EMPTY_GLARE_FENCE)
                || (stage == ResidentStage::Front && join_front)
                || (stage == ResidentStage::CameraOptics && (empty_camera || join_camera))
                || (stage == ResidentStage::FilmDensity && join_density.get())
                || (stage == ResidentStage::Dir && empty_dir)
                || (stage == ResidentStage::Grain && empty_grain);
            if !skip_empty {
                encoder.copy_buffer_to_buffer(&buf_b, 0, fence, 0, 4);
                let submitted_encoder = std::mem::replace(encoder,
                    self.device.audit_create_command_encoder(&Default::default()));
                let batch_start = std::time::Instant::now();
                failure_trace::reset();
                let mut attempt = ResidentBatchAttempt { stage, start: batch_start, completed: false };
                let mut submission = self.submit_tracked(submitted_encoder.finish());
                #[cfg(not(feature = "resource-audit"))]
                { submitted_writes = THREAD_WRITES.with(std::cell::Cell::get); }
                let slice = fence.slice(..);
                let (tx, rx) = std::sync::mpsc::channel();
                slice.map_async(wgpu::MapMode::Read, move |r| { let _ = tx.send(r); });
                self.await_maps(&rx, 1);
                submission.complete();
                let elapsed = batch_start.elapsed().as_secs_f64() * 1000.0;
                Self::record_batch(stage, elapsed);
                batch_wait_ms += elapsed as f32;
                completed_batches += 1;
                attempt.completed = true;
                THREAD_RESIDENT_PROGRESS.with(|v| v.set(Some(ResidentBatchProgress {
                    stage, completed_batches, batch_elapsed_ms: elapsed, chain_gpu_wait_ms: batch_wait_ms as f64 })));
                fence.unmap();
                // RESOURCE_AUDIT_BEGIN
                #[cfg(feature = "resource-audit")]
                {
                    crate::resource_audit::checkpoint(stage.as_str());
                }
                // RESOURCE_AUDIT_END
                drop(submission);
            }
            // No submitted work remains. Never invoke client code under the
            // device mutex, including callbacks that wait for ExportPermit.
            drop(execution.take());
            if !checkpoint() {
                // Queue writes (including initialization through mapped staging)
                // are retained until a submit. When cancelling a joined stage,
                // drain only those writes, never the abandoned computation.
                #[cfg(not(feature = "resource-audit"))]
                if skip_empty && THREAD_WRITES.with(std::cell::Cell::get) != submitted_writes
                {
                    let _execution = self.acquire_dispatch();
                    let mut drain = self.device.audit_create_command_encoder(&Default::default());
                    drain.clear_buffer(fence, 0, None);
                    let mut submission = self.submit_tracked(drain.finish());
                    let (tx, rx) = std::sync::mpsc::channel();
                    fence.slice(..).map_async(wgpu::MapMode::Read, move |r| { let _ = tx.send(r); });
                    self.await_maps(&rx, 1);
                    submission.complete();
                    fence.unmap();
                }
                return false;
            }
            execution = Some(self.acquire_dispatch());
            true
        };
        let dispatch = |encoder: &mut AuditCommandEncoder,
                        pipe: &wgpu::ComputePipeline,
                        bg: &AuditBindGroup,
                        n: u32| {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: None,
                timestamp_writes: None,
            });
            pass.set_pipeline(pipe);
            pass.set_bind_group(0, bg, &[]);
            pass.dispatch_workgroups(n.div_ceil(workgroup_size), 1, 1);
        };

        // 1. Front pass (hanatos or mallett): buf_a (rgb in) → buf_b (raw)
        if let Some((front, bg_front)) = front_state.as_ref() {
        let group = bg_front.as_ref().or_else(|| cam_mix_state.as_ref().map(|ms| &ms.bg))?;
        if fused_camera {
            let mut pass = encoder.begin_compute_pass(&Default::default());
            pass.set_pipeline(&front.shader.pipeline);
            pass.set_bind_group(0, group, &[]);
            pass.dispatch_workgroups(image.width.div_ceil(16), image.height.div_ceil(16), 1);
        } else {
            dispatch(&mut encoder, &front.shader.pipeline, group, n_pixels);
        }
        // 1a. Highlight boost on raw, before optical scatter.
        if let Some(hs) = highlight_state.as_ref() {
            hs.encode_passes(&mut encoder);
        }
        if past_front && !finish_batch(&mut encoder, ResidentStage::Front) { return None; }
        // ChainStop::Front taps the raw film exposure here (the
        // camera-diffusion input) — nothing later is encoded.
        if past_front {
        if p.stage_batched {
            diffusion_state = make_phase_diffusion_state();
            if !fused_camera { cam_mix_state = make_phase_cam_mix_state(); }
            camera_lens_blur_state = make_phase_camera_lens_blur_state();
        }
        // 1a. Camera diffusion filter in-place on buf_b (raw), before
        //     halation — mirrors the CPU filming order. The banded chain
        //     mixes a precomputed scattered field; the whole-frame chain
        //     runs the full downsample→blur→upsample→mix plan.
        if let Some(ms) = cam_mix_state.as_ref() {
            if !fused_camera { ms.encode_pass(&mut encoder); }
        } else if let Some(ds) = diffusion_state.as_ref() {
            if !ds.encode_passes_batched(&mut encoder, &buf_b, &mut |enc| finish_batch(enc, ResidentStage::CameraOptics)) { return None; }
        }
        // 1b. Camera lens blur on raw, after camera diffusion and before halation.
        if let Some(bs) = camera_lens_blur_state.as_ref() {
            let wg_xy = (image.width.div_ceil(16), image.height.div_ceil(16));
            bs.encode_passes(&mut encoder, wg_xy, &buf_b);
        }
        if !finish_batch(&mut encoder, ResidentStage::CameraOptics) { return None; }
        // A joined scatter only reads Aux0. Command encoding retains its
        // resources, and the next stage never writes Aux0. Full diffusion
        // and lens owners still retire strictly after their outer fence.
        if p.stage_batched {
            drop(diffusion_state.take());
            #[cfg(not(feature = "resource-audit"))]
            if mix_pool && let Some(ms) = cam_mix_state.as_ref().filter(|ms| !ms.resident) {
                export_tiles::retire(&self.device, TileSlot::Aux0, &ms._scattered_buf);
            }
            drop(cam_mix_state.take());
            drop(camera_lens_blur_state.take());
            let at = std::time::Instant::now();
            halation_state = make_phase_halation_state(fuse_density_log);
            Self::add_tile_ms(1, at);
        }
        // 1b. Halation in-place on buf_b. Uses buf_a as blur scratch (the
        //     input RGB image is no longer needed), buf_c / buf_d for the
        //     scatter outputs and halation accumulator.
        if let Some(hs) = halation_state.as_ref() {
            let wg_xy = (image.width.div_ceil(16), image.height.div_ceil(16));
            let mut optical_steps = 0;
            let scatter_group = if original_batches && !large_original {
                p.halation.as_ref().map_or(1, original_scatter_group)
            } else { 1 };
            // Keep the camera, film density and DIR retirement fences.
            // No additional image owner or second tile enters the queue.
            // Only scatter runs at this endpoint. Bound rounded-up FIR taps
            // including stores and reserve the final map as its fence.
            let scatter_to_map = (spatial_mix || export_scatter_mix) && stop == crate::ChainStop::ScatteredRaw
                && hs.scatter_blurs.iter().all(|job| job.resampling.is_none())
                && hs.scatter_blurs.iter().map(|job| job._kernel_buf.size() / 4 + 1).sum::<u64>()
                    .saturating_mul(u64::from(wg_xy.0) * u64::from(wg_xy.1) * 16 * 16 * 2) <= 128 * 1024 * 1024;
            let preview_fences = if preview_batches.optics_to_density && hs.scatter_blurs.iter()
                .chain(&hs.halation_blurs).all(|job| job.resampling.is_none()) {
                hd_optical_fences(wg_xy, hs.scatter_blurs.iter().chain(&hs.halation_blurs)
                    .map(|job| job._kernel_buf.size() / 4), self.batch_pressure.limit(192 * 1024 * 1024))
            } else { None };
            // The entire prefix is known now, including the actual phase,
            // output crop and which tent reductions are reused. Restrict
            // the new schedule to explicit uploads; the standalone path
            // remains a separate bitwise reference for identical tiles.
            let prefix_fences = (fast_prefix && !audit && upload.is_some() && p.stage_batched
                && highlight_state.is_none() && p.halation.as_ref().is_some_and(|hp|
                    hp.back_reflection.is_none() && hp.halation_n_bounces <= 3))
                .then(|| hs.prefix_fences(wg_xy, mapped_w * mapped_h, join_camera, empty_camera));
            let optics_to_density = prefix_fences.map_or_else(|| scatter_to_map || preview_joins || preview_fences == Some(0) ||
                ((original_batches || fast_prefix) && export_optics && hs.halation_blurs.len() <= 3 &&
                 bounded_original_optics(wg_xy, hs.scatter_blurs.iter().chain(&hs.halation_blurs)
                    .map(|job| (job._kernel_buf.size() / 4,
                        job.resampling.as_ref().map(|r| [r.width, r.height])))
                    .chain((fast_prefix && empty_camera).then_some((2, None)))
                    .chain(join_camera.then_some((5, None))))), |mask| mask == 0);
            // Only exchange optical planes for identical DIR buffers when
            // they are GPU-written, in order, in this same command encoder.
            // Charge stores, rounded groups, both axes and pointwise work.
            // A first DIR batch adds at most 64 Mi taps (checked below).
            if sized_preview && mappable && optics_to_density && preview_batches.dir
                && preview_batches.grain_to_tail && runs_density && p.diffusion.is_none()
                && stop == crate::ChainStop::Full && hs.scatter_blurs.iter()
                    .chain(&hs.halation_blurs).all(|job| job.resampling.is_none())
            {
                let work = hs.scatter_blurs.iter().chain(&hs.halation_blurs)
                    .fold(16u64, |total, job| total + 2 * (job._kernel_buf.size() / 4 + 1) + 3);
                join_density.set(preview_joins || work.saturating_mul(u64::from(wg_xy.0) * u64::from(wg_xy.1) * 256)
                    <= 80 * 1024 * 1024);
            }
            let hd_fences = if preview_batches.optics_to_density {
                // A missing estimate must fence each job, never all jobs at once.
                Some(preview_fences.unwrap_or(u8::MAX))
            } else if !cfg!(feature = "resource-audit") && !original_region
                && !optics_to_density && p.stage_batched && p.multiscale_origin.is_some()
                && p.camera_lens_blur_px.is_none() && p.neutral_media.is_none()
                && preview_in.is_some_and(|input| {
                    let [w,h] = input.size();
                    (if sized_preview { 1024 } else { 2049 }..=3072).contains(&w.max(h))
                        && input.sample_count() <= 3*1024*1024
                })
                && p.halation.as_ref().is_some_and(|h| h.back_reflection.is_none() && h.halation_n_bounces <= 3)
                && hs.scatter_blurs.iter().chain(&hs.halation_blurs).all(|job| job.resampling.is_none())
            {
                hd_optical_fences(wg_xy, hs.scatter_blurs.iter().chain(&hs.halation_blurs)
                    .map(|job| job._kernel_buf.size() / 4), self.batch_pressure.limit(192 * 1024 * 1024))
            } else { None };
            if !hs.encode_passes_batched(
                &mut encoder,
                &buf_a,
                n_pixels,
                workgroup_size,
                wg_xy,
                stop == crate::ChainStop::ScatteredRaw,
                fuse_scatter_pack,
                fuse_log_pack || hs.deferred_log.is_some(),
                &mut |enc| {
                    if optics_to_density { return true; }
                    optical_steps += 1;
                    if let Some(mask) = prefix_fences.or(hd_fences) {
                        if mask & (1 << (optical_steps - 1)) == 0 { return true; }
                    } else if fast_prefix || preview_batches.optics {
                        if optical_steps % 3 != 0 { return true; }
                    } else if optical_steps < scatter_group { return true; }
                    finish_batch(enc, ResidentStage::Halation)
                },
            ) { return None; }
        }
        // 2. log10 in-place on buf_b: raw → log_raw (skipped when fused into
        //    halation_finish_log or halation_finish_log_pack).
        let ran_halation_log = halation_state.as_ref().is_some_and(|hs| hs.halation_finish_log.is_some());
        if stop != crate::ChainStop::ScatteredRaw && !fuse_log_pack && !ran_halation_log && !fuse_density_log {
            let (log10_pipe, log10_bg, _keepalive) = bg_log10.get_or_insert_with(&make_bg_log10);
            dispatch(&mut encoder, &log10_pipe.pipeline, log10_bg, span.count);
        }
        }
        } else if p.start_at == crate::ChainStart::PostHalationRaw {
            if !direct_log {
                encoder.copy_buffer_to_buffer(&buf_a, 0, &buf_b, 0, img_bytes as u64);
            }
            let (log10_pipe, log10_bg, _keepalive) = bg_log10.get_or_insert_with(&make_bg_log10);
            dispatch(&mut encoder, &log10_pipe.pipeline, log10_bg, n_pixels);
        } else if p.start_at == crate::ChainStart::FilmLog {
            // FilmLog input is already logarithmic; keep it directly in buf_a
            // when DIR (`dir_log_in_a`) or no-DIR (`film_density_packed`) consumes
            // buf_a directly without a full-tile copy.
            if !dir_log_in_a && !film_density_packed {
                encoder.copy_buffer_to_buffer(&buf_a, 0, &buf_b, 0, img_bytes as u64);
            }
        }
        let mut dir_joined_to_finish = false;
        if runs_density {
        if quick_bytes > 0 {
            // Preserve the exact f32 log plane before DIR changes buf_b.
            encoder.copy_buffer_to_buffer(&buf_b, 0, readback.as_ref()?, img_bytes as u64, img_bytes as u64);
        }
        // 3. Density curve (film, normalized): buf_b (log_raw) → buf_a (density_cmy)
        if omitted_film {
            // No sensitometry, no interpolation and no implicit log-RGB clamp.
            encoder.copy_buffer_to_buffer(&buf_b,0,&buf_a,0,img_bytes as u64);
        } else if fuse_dir_density {
            // Fused directly into DIR's `density_dir_matmul` dispatch below.
        } else if fuse_density_log {
            let (params, axis, curves) = film_bindings.as_ref()?;
            let halo = halation_state.as_ref().and_then(|hs|
                hs.deferred_log.as_ref().map(|params| (params, &hs.buf_d)));
            let (pipe, bg) = self.density_raw_job(span, (params, axis, curves), &buf_b, &buf_a, None, halo);
            dispatch(&mut encoder, &pipe.pipeline, &bg, span.count);
        } else if film_density_packed {
            let (params_buf, log_exp_buf, curves_buf) = film_bindings.as_ref()?;
            let (entry, groups) = region_dispatch(cw, ch, grain_limit, "density_curve_pack");
            let pack_pipe = self.cached_entry(
                entry,
                FILM_DENSITY_PACK_WGSL,
                &[
                    wgpu::BufferBindingType::Uniform,
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: false },
                    wgpu::BufferBindingType::Uniform,
                ],
            );
            let region = [oy * image.width + ox, image.width, cw, cw * ch];
            let region_buf = mk_uniform("film_density_pack_region", bytemuck::bytes_of(&region));
            let pack_bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some("film_density_pack_bg"),
                layout: &pack_pipe.layout,
                entries: &[
                    AuditBindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                    AuditBindGroupEntry { binding: 1, resource: buf_a.as_entire_binding() },
                    AuditBindGroupEntry { binding: 2, resource: log_exp_buf.as_entire_binding() },
                    AuditBindGroupEntry { binding: 3, resource: curves_buf.as_entire_binding() },
                    AuditBindGroupEntry { binding: 4, resource: buf_b.as_entire_binding() },
                    AuditBindGroupEntry { binding: 5, resource: region_buf.as_entire_binding() },
                ],
            });
            encode_region(&mut encoder, &pack_pipe, &pack_bg, groups);
            if !grain_from_b {
                encoder.copy_buffer_to_buffer(&buf_b, 0, &buf_a, 0, final_bytes as u64);
            }
        } else {
        dispatch(
            &mut encoder,
            &density_pipe.as_ref()?.pipeline,
            bg_density_film.as_ref()?,
            span.count,
        );
        }
        if !finish_batch(&mut encoder, ResidentStage::FilmDensity) { return None; }
        // With a joined density stage the last optical write precedes the
        // first DIR write via normal command ordering. Neither plane is
        // host-written or mapped. Other paths retire after completion.
        if p.stage_batched {
            let raw_dir = fuse_density_log && fuse_dir_density;
            #[cfg(not(feature = "resource-audit"))]
            if let Some(hs) = halation_state.as_ref().filter(|_| phase_pool || export_temp_pool) {
                export_tiles::retire(&self.device, TileSlot::Temp0, &hs.buf_c);
                if !(raw_dir && hs.deferred_log.is_some()) {
                    export_tiles::retire(&self.device, TileSlot::Temp1, &hs.buf_d);
                }
            }
            // Transfer D directly. The first DIR dispatch consumes the
            // accumulator before the first separable blur overwrites D.
            let exposure = if raw_dir {
                halation_state.take().and_then(|hs| hs.deferred_log.map(|params|
                    DirExposure::Halo { params, accumulator: hs.buf_d }))
                    .unwrap_or(DirExposure::Raw)
            } else {
                drop(halation_state.take());
                DirExposure::Log
            };
            let at = std::time::Instant::now();
            dir_state = make_phase_dir_state(exposure);
            Self::add_tile_ms(2, at);
        }
        // 3b. DIR couplers (operates on buf_a, mutates buf_b → log_raw_corrected,
        //     re-interps density curve back into buf_a).
        if let Some(ds) = dir_state.as_ref() {
            let wg_xy = (image.width.div_ceil(16), image.height.div_ceil(16));
            // Keep 128 Mi for export, 64 Mi for preview, including joins.
            // A single long first axis must not share an optical submission.
            if join_density.get() && ds.axis_work(0) > 64 * 1024 * 1024 {
                join_density.set(false);
                if !finish_batch(&mut encoder, ResidentStage::FilmDensity) { return None; }
            }
            let dir_limit = if fast_finish && upload.is_some() && !cfg!(feature = "resource-audit") {
                128 * 1024 * 1024
            } else {
                64 * 1024 * 1024
            };
            let dir_fences = if preview_joins && join_density.get()
                && ds.shared_fir_work(wg_xy).is_some_and(|work| work <= dir_limit) {
                0
            } else {
                ds.fences_with_limit(dir_limit)
            };
            let hd_dir = sized_preview && p.multiscale_origin.is_some()
                && p.neutral_media.is_none() && p.camera_lens_blur_px.is_none()
                && preview_in.is_some_and(|input| {
                    let [w,h] = input.size();
                    (1024..=3072).contains(&w.max(h)) && input.sample_count() <= 3*1024*1024
                });
            let mut fences = if fast_finish || compact_batches || hd_dir || join_density.get() || preview_batches.dir {
                dir_fences
            } else { u8::MAX };
            let dir_mid = if dir_log_in_a { &buf_b } else { &buf_a };
            if !ds.encode_passes_batched(&mut encoder, dir_mid, n_pixels, workgroup_size, wg_xy,
                &mut |enc| {
                    let submit = fences & 1 != 0;
                    fences >>= 1;
                    !submit || finish_batch(enc, ResidentStage::Dir)
                }) { return None; }
            if dir_log_in_a && !grain_from_b {
                // Packed [cw x ch] corrected density landed in buf_b; move compact
                // bytes into buf_a before optional density_capture and grain.
                encoder.copy_buffer_to_buffer(&buf_b, 0, &buf_a, 0, final_bytes as u64);
            }
            // With one bounded DIR batch, A/B-only grain and direct
            // readback, keeping DIR planes until the final map costs no
            // additional image. Apply the same limit as the actual axes.
            let bounded_tail = (export_join_grain && p.start_at == crate::ChainStart::FilmLog
                    && (upload.is_some() || strided))
                || (sized_preview && preview_batches.grain_to_tail && runs_finish);
            if !cfg!(feature = "resource-audit")
                && p.stage_batched && mappable && bounded_tail && dir_fences == 0
            {
                dir_joined_to_finish = true;
            }
        }
        // Preserve the CPU stage-4 preview semantics: corrected density,
        // BEFORE grain and before print overwrites buf_a.
        if let Some(tap) = density_capture.as_ref() { tap.encode(&mut encoder); }
        if quick_bytes > 0 {
            // The density tap is after DIR and strictly before grain.
            encoder.copy_buffer_to_buffer(&buf_a, 0, readback.as_ref()?, 2 * img_bytes as u64, img_bytes as u64);
        }
        if !dir_joined_to_finish {
            if !finish_batch(&mut encoder, ResidentStage::Dir) { return None; }
            // Internal DIR fences precede its final vertical blur/subtract/density.
            // The independent density_capture owner must survive through readback.
            if p.stage_batched {
                #[cfg(not(feature = "resource-audit"))]
                if let Some(ds) = dir_state.as_ref().filter(|_| phase_pool || export_temp_pool) {
                    // All three planes have finished their last use, including the
                    // corrected-density gather. DIR always fences this batch.
                    export_tiles::retire(&self.device, TileSlot::Temp0, &ds._buf_correction);
                    export_tiles::retire(&self.device, TileSlot::Temp1, &ds._buf_gaussian);
                    export_tiles::retire(&self.device, TileSlot::Temp2, &ds._buf_mix);
                }
                drop(dir_state.take());
            }
        }
        }
        if compact.is_some() && !dir_packed && !film_density_packed && (ox != 0 || oy != 0 || cw != image.width) {
            // The tap has finished reading the full tile. Reuse the idle
            // ping-pong buffer, then restore the usual grain input in A.
            // These commands share the next submission and need no CPU fence.
            let (entry, groups) = region_dispatch(cw, ch, grain_limit, "main");
            let packed = self.cached_entry(entry, PACK_DENSITY, &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ]);
            let region = [oy * image.width + ox, image.width, cw, cw * ch];
            let param = mk_uniform("pack_density_region", bytemuck::bytes_of(&region));
            let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some("pack_density"),
                layout: &packed.layout,
                entries: &[
                    AuditBindGroupEntry { binding: 0, resource: param.as_entire_binding() },
                    AuditBindGroupEntry { binding: 1, resource: buf_a.as_entire_binding() },
                    AuditBindGroupEntry { binding: 2, resource: buf_b.as_entire_binding() },
                ],
            });
            encode_region(&mut encoder, &packed, &bg, groups);
            if !grain_from_b {
                encoder.copy_buffer_to_buffer(&buf_b, 0, &buf_a, 0, final_bytes as u64);
            }
        }
        let image = ChainDims { width: cw, height: ch };
        let n_pixels = cw * ch;
        let img_bytes = final_bytes;
        // Only join the bounded A/B-only grain variant. The tap remains
        // before print/scan; the owner lives through the final map. Never
        // synthesize a grain fence when replaying an existing negative.

        // Corrected-density input already resides in buf_a. No density or DIR
        // operation is repeated, and grain keeps the original f32 boundary.
        if runs_finish && !replay {
        if p.stage_batched {
            grain_state = make_phase_grain_state();
            neutral_grain_state = make_phase_neutral_grain_state();
        }
        if let Some(ng) = neutral_grain_state.as_ref() { ng.encode(&mut encoder, false, n_pixels); }
        // 3c. Grain (in-place on buf_a, optional post-blur via buf_b mid).
        if let Some(gs) = grain_state.as_ref() {
            let wg_xy = (image.width.div_ceil(16), image.height.div_ceil(16));
            gs.encode_passes(&mut encoder, n_pixels, workgroup_size, wg_xy);
        }
        if let Some(ng) = neutral_grain_state.as_ref() { ng.encode(&mut encoder, true, n_pixels); }
        #[cfg(not(feature = "resource-audit"))]
        if let Some(tile) = preview {
            tile.tap(&self.device, &mut encoder, &buf_a, img_bytes as u64);
        }
        if !join_grain {
            if !finish_batch(&mut encoder, ResidentStage::Grain) { return None; }
            if p.stage_batched { drop(grain_state.take()); drop(neutral_grain_state.take()); }
        }
        }
        if runs_finish {
        // Conversion, NaN sanitizing, tile-independent eligibility and band
        // packing happen once per immutable recipe. Unowned parameters keep
        // the local path and the same storage format for nonstandard spectra.
        let local_print = std::cell::OnceCell::new();
        let local_scan = std::cell::OnceCell::new();
        let print_source = || p.prepared_tables.and_then(|t| t.spectrum(p, true))
            .unwrap_or_else(|| local_print.get_or_init(|| Spectrum::new(
                film_channel_density, film_base_density, print_illuminant, Some(print_sensitivity))));
        let scan_source = || p.prepared_tables.and_then(|t| t.spectrum(p, false))
            .unwrap_or_else(|| local_scan.get_or_init(|| Spectrum::new(
                scan_cd_src, scan_bd_src, viewing_illuminant, None)));
        // Join only confirmed spectral lookups with the final map.
        // Direct scan bypasses print. Neither path has an enlarger or glare owner.
        let mut join_preview_tail = preview_batches.tail || fast_finish;
        let can_fuse_post_scan = !cfg!(feature = "resource-audit")
            && post_scan_state.is_some()
            && glare_state.is_none()
            && gamut_state.is_none()
            && scanner_lens_blur_state.is_none()
            && unsharp_state.is_none();
        let post_scan_mode = if can_fuse_post_scan {
            if p.output_cctf_encoding { 2u32 } else { 1u32 }
        } else {
            0u32
        };
        let vertical = grain_state.as_ref().and_then(|gs| gs.vertical.as_ref());
        let scan_gamut = gamut_state.as_ref().filter(|_| fuse_lookups && glare_state.is_none());
        let direct_tail = spectral_tables::OpticalTail {
            grain: vertical.filter(|_| p.scan_film),
            gamut: scan_gamut,
        };
        let mut ran_fused_gamut = false;
        let mut ran_fused_post_scan = false;
        #[cfg_attr(feature = "resource-audit", allow(unused_mut))]
        let mut fused_print_and_scan = false;
        #[cfg(not(feature = "resource-audit"))]
        if past_print
            && !p.scan_film
            && !omitted_film
            && !has_enlarger_diffusion
            && scan_params.media[0] == 0.0
            && (!p.stage_batched || fast_finish || preview_batches.tail)
        {
            if let (Some(print_grid), Some(scan_grid), Some((print_log_exp_buf, print_curves_buf, uniform_grid))) =
                (p.print_grid, p.scan_grid, print_bindings.as_ref())
            {
                fused_print_and_scan = self.encode_fused_print_scan(
                    &mut encoder,
                    &mut pending_grids,
                    SpectralPass {
                        grid: print_grid,
                        source: print_source(),
                        owner: p.prepared_tables,
                        norm: print_norm_for_shader,
                        projection: Projection::Print {
                            preflash: print_params.preflash,
                        },
                    },
                    spectral_tables::PrintCurveBinding {
                        log_exp: print_log_exp_buf,
                        curves: print_curves_buf,
                        k: print_log_exposure.len() as u32,
                        uniform_grid: *uniform_grid,
                        gamma_inv: [(1.0 / print_gamma) as f32; 3],
                    },
                    SpectralPass {
                        grid: scan_grid,
                        source: scan_source(),
                        owner: p.prepared_tables,
                        norm: scan_params.normalization,
                        projection: Projection::Scan {
                            matrix: [scan_params.col0, scan_params.col1, scan_params.col2],
                            bw,
                        },
                    },
                    post_scan_mode,
                    &buf_a,
                    &buf_b,
                    n_pixels,
                    spectral_tables::OpticalTail { grain: vertical, gamut: scan_gamut },
                );
                if fused_print_and_scan {
                    grain_core_packed = vertical.is_some() && compact.is_some();
                    ran_fused_gamut = scan_gamut.is_some();
                    ran_fused_post_scan = post_scan_mode != 0;
                }
            }
        }
        // 4 + 5. Printing: print_spectral (buf_a → buf_b) then the print
        //     density curve (buf_b → buf_a). Skipped for scan_film — the
        //     scan pass consumes the film density already in buf_a.
        if !p.scan_film && !fused_print_and_scan {
            // Film spectral data (for printing pass).
            let source = print_source();
            let (film_cd_f32, film_bd_f32) = (source.dyes.as_slice(), source.base.as_slice());
            let (print_illu_f32, print_sens_f32) = (source.light.as_slice(), source.sensitivity.as_slice());
            // 4. Print spectral: buf_a → buf_b (log_raw_print)
            let used_grid = p.print_grid.is_some_and(|grid| !omitted_film &&
                self.encode_spectral_lut(&mut encoder, &mut pending_grids, SpectralPass {
                    grid, source, owner: p.prepared_tables,
                    norm: print_norm_for_shader,
                    projection: Projection::Print { preflash: print_params.preflash },
                }, 0, &buf_a, &buf_b, n_pixels, spectral_tables::OpticalTail { grain: vertical, gamut: None }));
            if !used_grid {
                if let Some(gs) = grain_state.as_ref() { gs.restore_vertical(&mut encoder, &buf_a, &buf_b); }
                // Restore the original cancellation boundary before full
                // spectral work if the predicted grid failed validation.
                if join_grain && !finish_batch(&mut encoder, ResidentStage::Grain) { return None; }
                let film_cd_buf = mk_storage("film_cd", bytemuck::cast_slice(film_cd_f32));
                let film_bd_buf = mk_storage("film_bd", bytemuck::cast_slice(film_bd_f32));

                let print_illu_buf = mk_storage("print_illu", bytemuck::cast_slice(print_illu_f32));
                let print_sens_buf = mk_storage("print_sens", bytemuck::cast_slice(print_sens_f32));

                let print_params_buf = mk_uniform("print_params", bytemuck::bytes_of(&print_params));

                let print_pipe = self.cached_pipeline(
                    include_str!("../../spektrafilm-shaders/wgsl/print_spectral.wgsl"),
                    &[
                        wgpu::BufferBindingType::Uniform,
                        wgpu::BufferBindingType::Storage { read_only: true },
                        wgpu::BufferBindingType::Storage { read_only: true },
                        wgpu::BufferBindingType::Storage { read_only: true },
                        wgpu::BufferBindingType::Storage { read_only: true },
                        wgpu::BufferBindingType::Storage { read_only: true },
                        wgpu::BufferBindingType::Storage { read_only: false },
                    ],
                );
                let bg_print = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some("bg_print"),
                    layout: &print_pipe.layout,
                    entries: &[
                        AuditBindGroupEntry {
                            binding: 0,
                            resource: print_params_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 1,
                            resource: buf_a.as_entire_binding(),
                        }, // density_cmy
                        AuditBindGroupEntry {
                            binding: 2,
                            resource: film_cd_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 3,
                            resource: film_bd_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 4,
                            resource: print_illu_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 5,
                            resource: print_sens_buf.as_entire_binding(),
                        },
                        AuditBindGroupEntry {
                            binding: 6,
                            resource: buf_b.as_entire_binding(),
                        }, // log_raw_print
                    ],
                });
                dispatch(&mut encoder, &print_pipe.pipeline, &bg_print, n_pixels);
            }
            // Enlarger diffusion filter on linear print raw, between
            // print_spectral and the print density curves. The log→linear
            // conversion runs whenever the chain reaches this point —
            // including the PrintLinear pre-pass, which stops right after.
            if let Some(l2l) = enlarger_log_to_linear_state.as_ref() {
                l2l.encode_passes(&mut encoder, n_pixels);
            }
            join_preview_tail &= used_grid;
            if past_print && !join_preview_tail && !finish_batch(&mut encoder, ResidentStage::Print) { return None; }
            // ChainStop::PrintLinear taps the linear print light here (the
            // enlarger-diffusion input) — nothing later is encoded.
            if past_print {
                if p.stage_batched {
                    enlarger_diffusion_state = make_phase_enlarger_diffusion_state();
                    enl_mix_state = make_phase_enl_mix_state();
                }
                // The banded chain mixes a precomputed scattered field; the
                // whole-frame chain runs the full diffusion plan.
                if let Some(ms) = enl_mix_state.as_ref() {
                    ms.encode_pass(&mut encoder);
                } else if let Some(ds) = enlarger_diffusion_state.as_ref() {
                    if !ds.encode_passes_batched(&mut encoder, &buf_b, &mut |enc| finish_batch(enc, ResidentStage::Print)) { return None; }
                }
                if let Some(l2g) = enlarger_linear_to_log_state.as_ref() {
                    l2g.encode_passes(&mut encoder, n_pixels);
                }
                // 5. Density curve (print, raw curves): buf_b → buf_a (density_print)
                let bindings = print_bindings.as_ref()?;
                let density = print_density.get_or_insert_with(|| make_print_density(bindings));
                dispatch(
                    &mut encoder,
                    &density_pipe.as_ref()?.pipeline,
                    &density.0,
                    n_pixels,
                );
            }
        }
        // ChainStop::Front / PrintLinear end here — the stages below are
        // only encoded for a full chain run.
        if past_print {
        if !fused_print_and_scan {
        let source = scan_source();
        let (scan_cd_f32, scan_bd_f32) = (source.dyes.as_slice(), source.base.as_slice());
        let view_illu_f32 = source.light.as_slice();
        // 6. Scan spectral: buf_a → buf_b (unclipped linear RGB, or fused post-scan).
        let mut used_grid = false;
        #[cfg(not(feature = "resource-audit"))]
        {
            let mono_channel_mode = if p.scan_film && !omitted_film && scan_params.media[0] == 0.0 {
                source.mono_channel_mode
            } else {
                0u32
            };
            if mono_channel_mode != 0 {
                used_grid = p.scan_grid.is_some_and(|grid| {
                    self.encode_mono_scan_lut1d(
                        &mut encoder,
                        SpectralPass {
                            grid,
                            source,
                            owner: p.prepared_tables,
                            norm: scan_params.normalization,
                            projection: Projection::Scan {
                                matrix: [scan_params.col0, scan_params.col1, scan_params.col2],
                                bw,
                            },
                        },
                        post_scan_mode,
                        mono_channel_mode,
                        &buf_a,
                        &buf_b,
                        n_pixels,
                        direct_tail,
                    )
                });
            }
        }
        if !used_grid {
            used_grid = p.scan_grid.is_some_and(|grid| scan_params.media[0] == 0.0 &&
                self.encode_spectral_lut(&mut encoder, &mut pending_grids, SpectralPass {
                    grid, source, owner: p.prepared_tables,
                    norm: scan_params.normalization,
                    projection: Projection::Scan {
                        matrix: [scan_params.col0, scan_params.col1, scan_params.col2], bw,
                    },
                }, post_scan_mode, &buf_a, &buf_b, n_pixels, direct_tail));
        }
        if used_grid {
            grain_core_packed = direct_tail.grain.is_some() && compact.is_some();
            ran_fused_gamut = scan_gamut.is_some();
            ran_fused_post_scan = post_scan_mode != 0;
        } else {
            if p.scan_film && let Some(gs) = grain_state.as_ref() {
                gs.restore_vertical(&mut encoder, &buf_a, &buf_b);
            }
            // LUT eligibility can fail late. Drain the pending print (or
            // direct-scan grain) before the heavier full spectral fallback.
            if join_preview_tail && !p.scan_film && !finish_batch(&mut encoder, ResidentStage::Print) { return None; }
            if join_grain && p.scan_film && !finish_batch(&mut encoder, ResidentStage::Grain) { return None; }
            let scan_cd_buf = mk_storage("scan_cd", bytemuck::cast_slice(scan_cd_f32));
            let scan_bd_buf = mk_storage("scan_bd", bytemuck::cast_slice(scan_bd_f32));

            let view_illu_buf = mk_storage("view_illu", bytemuck::cast_slice(view_illu_f32));
            let cmf_x_buf = mk_storage(
                "cmf_x",
                bytemuck::cast_slice(&spektrafilm_math::spectral::CMF_X),
            );
            let cmf_y_buf = mk_storage(
                "cmf_y",
                bytemuck::cast_slice(&spektrafilm_math::spectral::CMF_Y),
            );
            let cmf_z_buf = mk_storage(
                "cmf_z",
                bytemuck::cast_slice(&spektrafilm_math::spectral::CMF_Z),
            );

            let scan_params_buf = mk_uniform("scan_params", bytemuck::bytes_of(&scan_params));

            let scan_pipe = self.cached_pipeline(
                include_str!("../../spektrafilm-shaders/wgsl/scan_spectral.wgsl"),
                &[
                    wgpu::BufferBindingType::Uniform,
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: false },
                ],
            );

            let bg_scan = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some("bg_scan"),
                layout: &scan_pipe.layout,
                entries: &[
                    AuditBindGroupEntry {
                        binding: 0,
                        resource: scan_params_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 1,
                        resource: buf_a.as_entire_binding(),
                    }, // density_print
                    AuditBindGroupEntry {
                        binding: 2,
                        resource: scan_cd_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 3,
                        resource: scan_bd_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 4,
                        resource: view_illu_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 5,
                        resource: cmf_x_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 6,
                        resource: cmf_y_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 7,
                        resource: cmf_z_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 8,
                        resource: buf_b.as_entire_binding(),
                    }, // final rgb
                ],
            });
            dispatch(&mut encoder, &scan_pipe.pipeline, &bg_scan, n_pixels);
        }
        join_preview_tail &= used_grid;
        }
        if !join_preview_tail && !finish_batch(&mut encoder, ResidentStage::Scan) { return None; }
        // Print's outer fence is BEFORE enlarger work. Scan is the first
        // existing outer boundary covering its final mix/log/density passes.
        if p.stage_batched {
            drop(enlarger_diffusion_state.take());
            #[cfg(not(feature = "resource-audit"))]
            if mix_pool && let Some(ms) = enl_mix_state.as_ref().filter(|ms| !ms.resident) {
                export_tiles::retire(&self.device, TileSlot::Aux0, &ms._scattered_buf);
            }
            drop(enl_mix_state.take());
        }
        // 6b. Glare (in place on buf_b).
        if let Some(gs) = glare_state.as_ref() {
            let wg_xy = (image.width.div_ceil(16), image.height.div_ceil(16));
            gs.encode_passes(&mut encoder, n_pixels, workgroup_size, wg_xy);
        }
        if !join_preview_tail && !finish_batch(&mut encoder, ResidentStage::Glare) { return None; }
        // 6c. Output gamut compression (in place on buf_b) — after glare,
        //     before unsharp, mirroring the CPU scanning order.
        #[cfg(test)]
        LOOKUP_FUSIONS.with(|f| f.set(u32::from(fuse_density_log)
            | u32::from(fuse_grain_v) << 1 | u32::from(ran_fused_gamut) << 2
            | u32::from(grain_core_packed) << 3 | u32::from(fused_print_and_scan) << 4));
        if let Some(gs) = gamut_state.as_ref().filter(|_| !ran_fused_gamut) {
            let (pipe, bg) = gs.binding(self, &buf_b);
            dispatch(&mut encoder, &pipe.pipeline, bg, n_pixels);
        }
        // 6d. Scanner lens blur — after glare/gamut, before unsharp.
        if let Some(bs) = scanner_lens_blur_state.as_ref() {
            let wg_xy = (image.width.div_ceil(16), image.height.div_ceil(16));
            bs.encode_passes(&mut encoder, wg_xy, &buf_b);
        }
        // 6d. Unsharp mask — last in-flight pass. Writes the final image
        //     back to buf_b so the readback path below is unchanged.
        if let Some(us) = unsharp_state.as_ref() {
            let wg_xy = (image.width.div_ceil(16), image.height.div_ceil(16));
            us.encode_passes(
                &mut encoder,
                n_pixels,
                workgroup_size,
                wg_xy,
                &buf_b,
                img_bytes as u64,
            );
        }
        // 6e. Final clamp + optional sRGB encode. This mirrors
        // Pipeline::apply_post_scan so the resident WGSL path can return
        // display-ready pixels without a CPU full-frame post pass. Skipped on
        // the export path (gamut + encode deferred to the CPU) or when fused
        // directly into scan_pchip / fused_print_scan / scan_mono1d.
        if !ran_fused_post_scan {
            if let Some(ps) = post_scan_state.as_ref() {
                ps.encode_passes(&mut encoder, n_pixels);
            }
        }
        }
        }

        if stop == crate::ChainStop::CorrectedDensity {
            encoder.copy_buffer_to_buffer(&buf_a, 0, &buf_b, 0, img_bytes as u64);
        }
        drop(finish_batch);
        // Delay the full-image map buffer until phase-local scratch has retired.
        // Unbatched preview retains its original allocation schedule.
        if p.stage_batched { readback = make_phase_readback(); }
        // Zero-copy path: when buf_b is mappable, skip the blit and map it
        // directly below. Otherwise stage it into the MAP_READ readback buffer.
        // Full resolution is retained through the exposure stage. Read only
        // globally aligned scatter cells or the actual film-log tile core.
        // A fused V + scan can write the requested core contiguously:
        // the halo remains available in A until the final vertical tap.
        // The existing readback and capture-tail code now sees only the core.
        let compact = compact.map(|r| {
            if !grain_core_packed { return r; }
            let [x, y, w, h] = r.core;
            FinishRegion { window: [r.window[0]+x, r.window[1]+y, w, h], core: [0, 0, w, h] }
        });
        let img_bytes = compact.map_or(final_bytes, |r| r.window[2] as usize * r.window[3] as usize * 12);
        if let Some(partial)=partial {
            let mut fused_pack_done = false;
            if let ExportReadback::Log([x, y, w, h]) = partial {
                if fuse_log_pack {
                    #[repr(C)]
                    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
                    struct LogPackParams {
                        start: u32,
                        src_w: u32,
                        out_w: u32,
                        count: u32,
                        has_acc: u32,
                        renormalize: u32,
                        _pad0: u32,
                        _pad1: u32,
                        scale: [f32; 4],
                        inv_factor: [f32; 4],
                    }
                    let has_acc = halation_state
                        .as_ref()
                        .is_some_and(|hs| !hs.halation_blurs.is_empty());
                    let (renormalize, scale, inv_factor) = if has_acc {
                        let hp = p.halation.as_ref().expect("halation params for accumulator");
                        (
                            u32::from(hp.halation_renormalize),
                            [hp.halation_a_tot[0], hp.halation_a_tot[1], hp.halation_a_tot[2], 0.0],
                            [
                                1.0 / (1.0 + hp.halation_a_tot[0]),
                                1.0 / (1.0 + hp.halation_a_tot[1]),
                                1.0 / (1.0 + hp.halation_a_tot[2]),
                                0.0,
                            ],
                        )
                    } else {
                        (0, [0.0; 4], [1.0, 1.0, 1.0, 0.0])
                    };
                    let acc_buf = halation_state
                        .as_ref()
                        .filter(|_| has_acc)
                        .map_or(&buf_b, |hs| &hs.buf_d);
                    let (entry, groups) = region_dispatch(w, h, grain_limit, "main");
                    let job = self.cached_entry(entry,
                        include_str!("../../spektrafilm-shaders/wgsl/halation_finish_log_pack.wgsl"),
                        &[
                            wgpu::BufferBindingType::Uniform,
                            wgpu::BufferBindingType::Storage { read_only: true },
                            wgpu::BufferBindingType::Storage { read_only: true },
                            wgpu::BufferBindingType::Storage { read_only: false },
                        ],
                    );
                    let params = mk_uniform(
                        "export_log_pack_params",
                        bytemuck::bytes_of(&LogPackParams {
                            start: y * image.width + x,
                            src_w: image.width,
                            out_w: w,
                            count: w * h,
                            has_acc: u32::from(has_acc),
                            renormalize,
                            _pad0: 0,
                            _pad1: 0,
                            scale,
                            inv_factor,
                        }),
                    );
                    let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                        label: Some("export_log_pack_bg"),
                        layout: &job.layout,
                        entries: &[
                            AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                            AuditBindGroupEntry { binding: 1, resource: buf_b.as_entire_binding() },
                            AuditBindGroupEntry { binding: 2, resource: acc_buf.as_entire_binding() },
                            AuditBindGroupEntry { binding: 3, resource: buf_a.as_entire_binding() },
                        ],
                    });
                    {
                        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                            label: Some("export_log_pack"),
                            timestamp_writes: None,
                        });
                        pass.set_pipeline(&job.pipeline);
                        pass.set_bind_group(0, &bg, &[]);
                        pass.dispatch_workgroups(groups[0], groups[1], 1);
                    }
                    fused_pack_done = true;
                } else if fuse_scatter_pack
                    && let (Some(hp), Some(hs)) = (p.halation.as_ref(), halation_state.as_ref())
                {
                    #[repr(C)]
                    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
                    struct ScatterPackParams {
                        start: u32,
                        src_w: u32,
                        out_w: u32,
                        count: u32,
                        scatter_amount: f32,
                        _pad0: u32,
                        _pad1: u32,
                        _pad2: u32,
                        tail_weight: [f32; 4],
                    }
                    let (entry, groups) = region_dispatch(w, h, grain_limit, "main");
                    let job = self.cached_entry(entry,
                        include_str!("../../spektrafilm-shaders/wgsl/scatter_mix_pack.wgsl"),
                        &[
                            wgpu::BufferBindingType::Uniform,
                            wgpu::BufferBindingType::Storage { read_only: true },
                            wgpu::BufferBindingType::Storage { read_only: true },
                            wgpu::BufferBindingType::Storage { read_only: true },
                            wgpu::BufferBindingType::Storage { read_only: false },
                        ],
                    );
                    let params = mk_uniform(
                        "export_scatter_pack_params",
                        bytemuck::bytes_of(&ScatterPackParams {
                            start: y * image.width + x,
                            src_w: image.width,
                            out_w: w,
                            count: w * h,
                            scatter_amount: hp.scatter_amount,
                            _pad0: 0,
                            _pad1: 0,
                            _pad2: 0,
                            tail_weight: [
                                hp.scatter_tail_weight[0],
                                hp.scatter_tail_weight[1],
                                hp.scatter_tail_weight[2],
                                0.0,
                            ],
                        }),
                    );
                    let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                        label: Some("export_scatter_pack_bg"),
                        layout: &job.layout,
                        entries: &[
                            AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                            AuditBindGroupEntry { binding: 1, resource: hs.buf_c.as_entire_binding() },
                            AuditBindGroupEntry { binding: 2, resource: hs.buf_d.as_entire_binding() },
                            AuditBindGroupEntry { binding: 3, resource: buf_b.as_entire_binding() },
                            AuditBindGroupEntry { binding: 4, resource: buf_a.as_entire_binding() },
                        ],
                    });
                    {
                        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                            label: Some("export_scatter_pack"),
                            timestamp_writes: None,
                        });
                        pass.set_pipeline(&job.pipeline);
                        pass.set_bind_group(0, &bg, &[]);
                        pass.dispatch_workgroups(groups[0], groups[1], 1);
                    }
                    fused_pack_done = true;
                }
            }
            if !fused_pack_done {
                let (pack_entry, pack_groups) = region_dispatch(mapped_w, mapped_h, grain_limit, "main");
                let (source, words, groups) = match partial {
                    ExportReadback::Log([x,y,w,h]) => (
                        PACK_DENSITY,
                        [y*image.width+x, image.width, w, w*h, 0, 0, 0, 0],
                        pack_groups),
                    ExportReadback::ScatterBoxes([x,y,w,h]) => (
                        include_str!("../../spektrafilm-shaders/wgsl/preview_scatter_boxes.wgsl"),
                        [image.width,image.height,mapped_w,mapped_h,x,y,w,h],
                        [mapped_w.div_ceil(16),mapped_h.div_ceil(16)]),
                    ExportReadback::Boxes(d) => (
                        include_str!("../../spektrafilm-shaders/wgsl/downsample_area.wgsl"),
                        [image.width,image.height,mapped_w,mapped_h,d,0,0,0],
                        [mapped_w.div_ceil(16),mapped_h.div_ceil(16)]),
                };
                let entry = if matches!(partial, ExportReadback::Log(_)) { pack_entry } else { "main" };
                let job=self.cached_entry(entry,source,&[wgpu::BufferBindingType::Uniform,
                    wgpu::BufferBindingType::Storage {read_only:true},
                    wgpu::BufferBindingType::Storage {read_only:false}]);
                let params=mk_uniform("export_readback_box",bytemuck::cast_slice(&words));
                let bg=self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label:Some("export_readback_box"), layout:&job.layout,
                    entries:&[
                        AuditBindGroupEntry{binding:0,resource:params.as_entire_binding()},
                        AuditBindGroupEntry{binding:1,resource:buf_b.as_entire_binding()},
                        AuditBindGroupEntry{binding:2,resource:buf_a.as_entire_binding()},
                    ]});
                {
                    let mut pass=encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                        label:Some("export_pack"),timestamp_writes:None});
                    pass.set_pipeline(&job.pipeline);
                    pass.set_bind_group(0,&bg,&[]);
                    pass.dispatch_workgroups(groups[0],groups[1],1);
                }
            }
            encoder.copy_buffer_to_buffer(&buf_a,0,readback.as_ref().unwrap_or(&buf_b),0,img_bytes as u64);
        } else if let Some(rb) = readback.as_ref() {
            encoder.copy_buffer_to_buffer(&buf_b, 0, rb, 0, img_bytes as u64);
        }
        // All image compute/copy passes are finished before writing this
        // tail. No shader is dispatched after this copy. Existing shaders use
        // explicit pixel dimensions. The physical length guards can only
        // reject out-of-bounds work. Image copies likewise use img_bytes. The original image prefix therefore remains unchanged.
        if let Some(tap) = density_capture.as_ref() {
            encoder.copy_buffer_to_buffer(&tap.gathered, 0,
                readback.as_ref().unwrap_or(&buf_b), img_bytes as u64, capture_bytes);
        }
        // Everything since function entry: CPU-side param prep, buffer
        // creation/uploads, and command encoding.
        let before_readback_ms = t_start.elapsed().as_secs_f32() * 1000.0;
        let cpu_setup_ms = before_readback_ms - batch_wait_ms;
        let final_stage = match p.stop_after { crate::ChainStop::CorrectedDensity=>ResidentStage::Dir, crate::ChainStop::Front=>ResidentStage::Front,
            crate::ChainStop::FilmLog=>ResidentStage::FilmLog, crate::ChainStop::ScatteredRaw=>ResidentStage::Halation,
            crate::ChainStop::PrintLinear=>ResidentStage::Print, crate::ChainStop::Full=>ResidentStage::Output };
        failure_trace::reset();
        let mut attempt = ResidentBatchAttempt { stage: final_stage, start: std::time::Instant::now(), completed: false };
        let mut submission = self.submit_tracked(encoder.finish());

        // Final full image sync after any completed intermediate fences. Map buf_b directly on the zero-copy
        // path, or the staging buffer otherwise.
        let map_target = readback.as_ref().unwrap_or(&buf_b);
        let map_end = img_bytes as u64 + capture_bytes + quick_bytes;
        let map_aligned = if cfg!(feature = "resource-audit") {
            map_end
        } else {
            map_end.next_multiple_of(wgpu::MAP_ALIGNMENT).min(map_target.size())
        };
        let slice = map_target.slice(..map_aligned);
        let (tx, rx) = std::sync::mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |r| {
            let _ = tx.send(r);
        });
        #[cfg(not(feature = "resource-audit"))]
        if let Some((ticket, core)) = _defer
            && upload.is_some() && was_prepared && mappable && p.stage_batched
            && (fast_prefix || fast_finish || export_scatter_mix
                || p.start_at == crate::ChainStart::PostHalationRaw)
            && pending_grids.is_empty() && readback.is_none()
            && quick.is_none() && preview_out.is_none() && !replay
            && let Some(identity) = export_tiles::identity(&self.device)
        {
            // Submission has happened. Writes *for the next tile* enter a
            // later queue submission. Return GPU-only scratch and uniforms
            // to the same scoped encoder, but never recycle this mapped
            // readback until the ticket has completed. A preupload has
            // its own pending MAP_WRITE callback, never a shared mapping.
            uniforms.complete();
            if capture_pool && let Some(tap) = density_capture.as_ref() {
                export_tiles::retire(&self.device, TileSlot::Aux1, &tap._offsets);
                export_tiles::retire(&self.device, TileSlot::Aux2, &tap.gathered);
            }
            if let Some(buffer) = fence.as_ref() {
                export_tiles::retire(&self.device, TileSlot::Completion, buffer);
            }
            if let Some(hs) = halation_state.as_ref() {
                export_tiles::retire(&self.device, TileSlot::Temp0, &hs.buf_c);
                export_tiles::retire(&self.device, TileSlot::Temp1, &hs.buf_d);
            }
            if let Some(ds) = dir_state.as_ref().filter(|_| export_temp_pool) {
                export_tiles::retire(&self.device, TileSlot::Temp0, &ds._buf_correction);
                export_tiles::retire(&self.device, TileSlot::Temp1, &ds._buf_gaussian);
                export_tiles::retire(&self.device, TileSlot::Temp2, &ds._buf_mix);
            }
            self.retire_preupload_buffer(buf_a, execution.as_ref().expect("dispatch guard"));
            let samples = capture.as_deref_mut().filter(|_| density_capture.is_some())
                .map(|v| std::mem::take(&mut v.samples));
            let output = buf_b;
            let region = compact.or_else(|| {
                ((mapped_w, mapped_h) != (core[2], core[3]))
                    .then_some(FinishRegion { window: [0, 0, mapped_w, mapped_h], core })
            });
            *ticket = Some(crate::ExportSubmission { resolve: Some(Box::new(move |publish, tap| {
                let wait = std::time::Instant::now();
                self.await_maps(&rx, 1);
                submission.complete();
                attempt.finish();
                let ms = wait.elapsed().as_secs_f64() * 1000.;
                Self::record_batch(final_stage, ms);
                THREAD_RESIDENT_PROGRESS.with(|v| v.set(Some(ResidentBatchProgress {
                    stage: final_stage, completed_batches: completed_batches + 1,
                    batch_elapsed_ms: ms, chain_gpu_wait_ms: ms + f64::from(batch_wait_ms),
                })));
                let start = std::time::Instant::now();
                let data = publish.then(|| {
                    let guard = output.slice(..map_aligned).get_mapped_range();
                    if let (Some(tap), Some(samples)) = (tap, samples) {
                        if tap.samples == samples {
                            tap.result = decode_density_samples(&samples, &guard[img_bytes..map_end as usize]);
                        }
                    }
                    let mapped: &[f32] = bytemuck::cast_slice(&guard[..img_bytes]);
                    let rect = region.map_or([0,0,mapped_w,mapped_h], |r| r.core);
                    let size = region.map_or([mapped_w,mapped_h], |r| [r.window[2], r.window[3]]);
                    self.copy_export_window(mapped, size, rect)
                        .map(|data| (rect[2], rect[3], data))
                });
                output.unmap();
                if export_tiles::identity(&self.device).is_some_and(|v| std::sync::Arc::ptr_eq(&v, &identity)) {
                    export_tiles::retire(&self.device, TileSlot::Output, &output);
                }
                let (width, height, data) = data??;
                tile_metrics::readback(ms, start.elapsed().as_secs_f64() * 1000., true);
                Self::record_transfer(f64::from(cpu_setup_ms), upload_ms, start);
                ((width, height) == (core[2],core[3]) && data.len() == (width*height*3) as usize)
                    .then_some(crate::ExportRgb { width, height, data })
            })) });
            return Some(ChainReadback::Pending);
        }
        let map_wait = std::time::Instant::now();
        self.await_maps(&rx, 1);
        let map_wait_ms = map_wait.elapsed().as_secs_f64()*1000.;
        submission.complete();
        Self::record_batch(final_stage,attempt.start.elapsed().as_secs_f64()*1000.0);
        let gpu_wait_ms = batch_wait_ms + t_start.elapsed().as_secs_f32() * 1000.0 - before_readback_ms;
        attempt.completed = true;
        THREAD_RESIDENT_PROGRESS.with(|v| v.set(Some(ResidentBatchProgress { stage: final_stage,
            completed_batches: completed_batches + 1, batch_elapsed_ms: attempt.start.elapsed().as_secs_f64() * 1000.0,
            chain_gpu_wait_ms: gpu_wait_ms as f64 })));
        let data = slice.get_mapped_range();
        let readback_start = std::time::Instant::now();
        let mapped_pixels: &[f32] = bytemuck::cast_slice(&data[..img_bytes]);
        let owned = preview_out.is_none().then(|| {
            #[cfg(not(feature = "resource-audit"))]
            if upload.is_some() {
                if let Some(region) = compact {
                    return self.copy_export_window(mapped_pixels,
                        [region.window[2], region.window[3]], region.core);
                }
                return Some(self.copy_export_rgb(mapped_pixels));
            }
            Some(mapped_pixels.to_vec())
        });
        if upload.is_some() {
            tile_metrics::readback(map_wait_ms, readback_start.elapsed().as_secs_f64()*1000., false);
        }
        let valid = preview_out.is_none_or(|dest| match compact {
            Some(region) => dest.read_compact(mapped_pixels, region.window),
            None if dest.scatter_boxes => dest.read_scatter_boxes(mapped_pixels),
            None => dest.read_mapped(mapped_pixels),
        });
        if let (Some(request), Some(_tap)) = (capture.as_deref_mut(), density_capture.as_ref()) {
            request.result = decode_density_samples(&request.samples, &data[img_bytes..map_end as usize]);
            // RESOURCE_AUDIT_BEGIN
            #[cfg(feature = "resource-audit")]
            {
                if let Some(values) = request.result.as_ref() {
                    crate::resource_audit::observe_host("density_sample_results",
                        crate::resource_audit::HostObservationKind::VecCapacity,
                        values.capacity() as u64 * std::mem::size_of::<(u32, [f32; 3])>() as u64);
                }
            }
            // RESOURCE_AUDIT_END
        }
        if let Some(taps) = quick.take() {
            let values: &[f32] = bytemuck::cast_slice(&data[img_bytes..map_end as usize]);
            let (log, density) = values.split_at(img_bytes / 4);
            taps.film_log = log.to_vec();
            taps.corrected_density = density.to_vec();
        }
        drop(data);
        map_target.unmap();
        // Publish only after the final GPU fence. A cancelled render cannot
        // leave uninitialized tables for a later preview or tile.
        self.tables.complete(pending_grids);
        #[cfg(not(feature = "resource-audit"))]
        uniforms.complete();
        #[cfg(not(feature = "resource-audit"))]
        if capture_pool && let Some(tap) = density_capture.as_ref() {
            export_tiles::retire(&self.device, TileSlot::Aux1, &tap._offsets);
            export_tiles::retire(&self.device, TileSlot::Aux2, &tap.gathered);
        }
        drop(density_capture);

        // Release remaining effect owners before f64 conversion. Image bind
        // groups still retain buf_a/b: keep ping-pong bytes charged through
        // conversion. Dropping local buffer handles alone is not release.
        #[cfg(not(feature = "resource-audit"))]
        if pool || upload.is_some() {
            // These resources cannot be requested by a later tile until this
            // call returns. The queue completed, all map guards are gone.
            if !was_prepared || !mappable || replay { export_tiles::retire(&self.device, TileSlot::Input, &buf_a); }
            export_tiles::retire(&self.device, TileSlot::Output, &buf_b);
            if (phase_pool || upload.is_some()) && let Some(buffer) = fence.as_ref() {
                export_tiles::retire(&self.device, TileSlot::Completion, buffer);
            }
            if let Some(hs) = halation_state.as_ref().filter(|_| phase_pool || export_temp_pool || (fast_prefix && upload.is_some() && p.stage_batched)) {
                export_tiles::retire(&self.device, TileSlot::Temp0, &hs.buf_c);
                export_tiles::retire(&self.device, TileSlot::Temp1, &hs.buf_d);
            }
            if let Some(ds) = dir_state.as_ref().filter(|_| phase_pool || export_temp_pool) {
                export_tiles::retire(&self.device, TileSlot::Temp0, &ds._buf_correction);
                export_tiles::retire(&self.device, TileSlot::Temp1, &ds._buf_gaussian);
                export_tiles::retire(&self.device, TileSlot::Temp2, &ds._buf_mix);
            }
        }
        drop(buf_b);
        drop(readback);
        drop(halation_state);
        drop(highlight_state);
        drop(diffusion_state);
        drop(cam_mix_state);
        drop(enlarger_diffusion_state);
        drop(enl_mix_state);
        drop(enlarger_log_to_linear_state);
        drop(enlarger_linear_to_log_state);
        drop(camera_lens_blur_state);
        drop(unsharp_state);
        drop(gamut_state);
        drop(glare_state);
        drop(scanner_lens_blur_state);
        drop(grain_state);
        drop(neutral_grain_state);
        drop(dir_state);
        drop(post_scan_state);
        drop(front_state);
        drop(bg_log10);
        drop(bg_density_film);
        drop(film_bindings);
        drop(print_density);
        drop(print_bindings);
        #[cfg(not(feature = "resource-audit"))]
        {
            if was_prepared && mappable && !replay {
                if let Some(guard) = execution.as_ref() {
                    self.retire_preupload_buffer(buf_a, guard);
                } else {
                    drop(buf_a);
                }
            } else {
                drop(buf_a);
            }
            if let Some(staging_in) = prepared.take() {
                if let Some(guard) = execution.as_ref() {
                    self.retire_preupload_buffer(staging_in, guard);
                } else {
                    drop(staging_in);
                }
            }
        }
        #[cfg(feature = "resource-audit")]
        drop(buf_a);

        // On error the map and its pinned owners have already been released.
        if !valid { return None; }
        let result = if let Some(copied) = owned {
            // Propagate an invalid core only after unmapping and retiring
            // all resources, just like the deferred submission path.
            let mut data = copied?;
            let (width, height) = if let Some(region) = compact {
                if upload.is_some() && !cfg!(feature = "resource-audit") {
                    (region.core[2], region.core[3])
                } else {
                    if !crate::finite_f32(&data) { return None; }
                    region.trim(&mut data)
                }
            } else {
                (mapped_w, mapped_h)
            };
            ChainReadback::Owned(crate::ExportRgb { width, height, data })
        } else {
            ChainReadback::PreviewWritten { supports_original_patch }
        };
        Self::record_transfer(f64::from(cpu_setup_ms),upload_ms,readback_start);
        // RESOURCE_AUDIT_BEGIN
        #[cfg(feature = "resource-audit")]
        {
            crate::resource_audit::checkpoint("resident_complete");
        }
        // RESOURCE_AUDIT_END
        tracing::debug!(
            cpu_setup_ms = format!("{cpu_setup_ms:.1}"),
            gpu_wait_ms = format!("{gpu_wait_ms:.1}"),
            readback_ms = format!(
                "{:.1}",
                t_start.elapsed().as_secs_f32() * 1000.0 - cpu_setup_ms - gpu_wait_ms
            ),
            completed_batches,
            "film chain timings"
        );
        Some(result)
    }

    /// Get-or-compile a pipeline by shader source + binding layout. Cached by
    /// shader source pointer.
    fn cached_pipeline(&self, source: &'static str, bindings: &[wgpu::BufferBindingType]) -> CachedPipelineRef {
        self.cached_entry("main", source, bindings)
    }

    // One layout per (static source, entry). The direct and in-place
    // logarithms have different bindings in the same module.
    fn cached_entry(
        &self,
        entry: &'static str,
        shader_source: &'static str,
        binding_types: &[wgpu::BufferBindingType],
    ) -> CachedPipelineRef {
        let key = (shader_source.as_ptr() as usize, shader_source.len(), entry);
        let lock = || self.pipeline_cache.lock().unwrap_or_else(|poison| poison.into_inner());
        if let Some(cached) = lock().get(&key).cloned() { return cached; }
        // Never hold the cache mutex across a driver call, including shader
        // creation and pipeline compilation. Races publish only one entry.
        let compiled = {
            let entries: Vec<wgpu::BindGroupLayoutEntry> = binding_types
                .iter()
                .enumerate()
                .map(|(i, &ty)| wgpu::BindGroupLayoutEntry {
                    binding: i as u32,
                    visibility: wgpu::ShaderStages::COMPUTE,
                    ty: wgpu::BindingType::Buffer {
                        ty,
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                })
                .collect();
            let shader = self.create_compute_shader(shader_source);
            let bind_group_layout =
                self.device
                    .create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
                        label: Some("compute_layout"),
                        entries: &entries,
                    });
            let pipeline_layout =
                self.device
                    .create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
                        label: Some("compute_pipeline_layout"),
                        bind_group_layouts: &[&bind_group_layout],
                        push_constant_ranges: &[],
                    });
            let pipeline = self
                .device
                .create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                    label: Some("compute_pipeline"),
                    layout: Some(&pipeline_layout),
                    module: &shader,
                    entry_point: Some(entry),
                    compilation_options: Default::default(),
                    cache: self.vk_pipeline_cache.as_ref(),
                });
            CachedPipelineRef {
                pipeline, layout: bind_group_layout,
                paired_fir: matches!(shader_source, ORIGINAL_FIR_H | ORIGINAL_FIR_V | ORIGINAL_FIR_ACCUMULATE),
            }
        };
        assert!(self.is_healthy(), "GPU_DEVICE_RETIRED");
        let out = lock().entry(key).or_insert_with(|| compiled.clone()).clone();
        self.schedule_pipeline_cache_flush();
        out
    }
}

#[cfg(feature = "wgpu-backend")]
#[derive(Clone)]
struct CachedPipelineRef {
    pipeline: wgpu::ComputePipeline,
    layout: wgpu::BindGroupLayout,
    paired_fir: bool,
}

impl CachedPipelineRef {
    #[inline]
    fn blur_cols(&self, logical: u32) -> u32 {
        if self.paired_fir { logical.div_ceil(2) } else { logical }
    }
}

#[cfg(feature = "wgpu-backend")]
struct GpuBuffer {
    data: Vec<u8>,
    binding_type: wgpu::BufferBindingType,
    usage: wgpu::BufferUsages,
}

#[cfg(feature = "wgpu-backend")]
impl GpuBuffer {
    fn uniform(data: &[u8]) -> Self {
        Self {
            data: data.to_vec(),
            binding_type: wgpu::BufferBindingType::Uniform,
            usage: wgpu::BufferUsages::UNIFORM,
        }
    }
    fn storage_ro(data: &[u8]) -> Self {
        Self {
            data: data.to_vec(),
            binding_type: wgpu::BufferBindingType::Storage { read_only: true },
            usage: wgpu::BufferUsages::STORAGE,
        }
    }
    fn storage_rw(data: &[u8]) -> Self {
        Self {
            data: data.to_vec(),
            binding_type: wgpu::BufferBindingType::Storage { read_only: false },
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
        }
    }
}

#[cfg(feature = "wgpu-backend")]
impl ComputeBackend for WgpuBackend {
    fn colorspace_convert(&self, img: &ImageBuf, matrix: &[[f32; 3]; 3]) -> ImageBuf {
        let fallback = || self.fallback_cpu().colorspace_convert(img, matrix);
        if !self.admits_rgb(img, true) { return fallback(); }
        let n_pixels = img.pixel_count() as u32;
        // Row-major 3x3 matrix packed as three vec4s (std140 alignment).
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            n_pixels: u32,
            _pad0: u32,
            _pad1: u32,
            _pad2: u32,
            m_row0: [f32; 4],
            m_row1: [f32; 4],
            m_row2: [f32; 4],
        }
        let params = Params {
            n_pixels,
            _pad0: 0,
            _pad1: 0,
            _pad2: 0,
            m_row0: [matrix[0][0], matrix[0][1], matrix[0][2], 0.0],
            m_row1: [matrix[1][0], matrix[1][1], matrix[1][2], 0.0],
            m_row2: [matrix[2][0], matrix[2][1], matrix[2][2], 0.0],
        };
        let input_f32 = scalars_to_f32(&img.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];
        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/colorspace_convert.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            2,
        ) else { return fallback(); };
        ImageBuf::from_data(img.width, img.height, f32_to_scalars(result))
    }
    fn cctf_encode_srgb(&self, img: &ImageBuf) -> ImageBuf {
        let fallback = || self.fallback_cpu().cctf_encode_srgb(img);
        if !self.admits_rgb(img, true) { return fallback(); }
        let n_pixels = img.pixel_count() as u32;
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            n_pixels: u32,
            _pad: [u32; 3],
        }
        let params = Params {
            n_pixels,
            _pad: [0; 3],
        };
        let input_f32 = scalars_to_f32(&img.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];
        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/cctf_encode_srgb.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            2,
        ) else { return fallback(); };
        ImageBuf::from_data(img.width, img.height, f32_to_scalars(result))
    }
    fn cctf_decode_srgb(&self, img: &ImageBuf) -> ImageBuf {
        let fallback = || self.fallback_cpu().cctf_decode_srgb(img);
        if !self.admits_rgb(img, true) { return fallback(); }
        let n_pixels = img.pixel_count() as u32;
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            n_pixels: u32,
            _pad: [u32; 3],
        }
        let params = Params {
            n_pixels,
            _pad: [0; 3],
        };
        let input_f32 = scalars_to_f32(&img.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];
        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/cctf_decode_srgb.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            2,
        ) else { return fallback(); };
        ImageBuf::from_data(img.width, img.height, f32_to_scalars(result))
    }
    fn gaussian_blur(&self, img: &ImageBuf, sigma: f32) -> ImageBuf {
        if sigma <= 0.0 {
            return img.clone();
        }
        // For very small sigmas the FIR overhead dominates; CPU path is fine.
        // For practical halation/glare sigmas (1-40 pixels) the GPU is much faster.
        self.gaussian_blur_gpu(img, sigma)
    }
    #[cfg(not(feature = "resource-audit"))]
    fn gaussian_blur_session<'a>(&'a self, img: &'a ImageBuf)
        -> Option<Box<dyn FnMut(f32) -> ImageBuf + 'a>> {
        self.gaussian_blur_core_session(img, [0, 0, img.width, img.height])
    }
    #[cfg(not(feature = "resource-audit"))]
    fn gaussian_blur_series<'a>(&'a self, img: &'a ImageBuf) -> Option<crate::GaussianSeries<'a>> {
        let bytes = u64::from(img.width).checked_mul(u64::from(img.height))?.checked_mul(12)?;
        if !self.mappable_primary_buffers() || bytes.checked_next_multiple_of(wgpu::MAP_ALIGNMENT)?
            > self.max_storage_buffer_binding_size().min(self.device.limits().max_buffer_size) {
            return None;
        }
        // Enforce the same shape and dispatch limits before any allocation.
        self.validate_gaussian_core(img, [0, 0, img.width, img.height])?;
        Some(Box::new(move |sigmas, checkpoint, consume| {
            self.map_gaussian_series(img, sigmas, checkpoint, consume)
        }))
    }
    #[cfg(not(feature="resource-audit"))]
    fn gaussian_blur_core_session<'a>(&'a self, img: &'a ImageBuf, core: [u32; 4])
        -> Option<Box<dyn FnMut(f32) -> ImageBuf + 'a>> {
        self.validate_gaussian_core(img, core)?;
        let [x, y, w, h] = core;
        let mut planes = None;
        Some(Box::new(move |sigma| {
            if sigma <= 0.0 {
                let mut data = Vec::with_capacity((w*h*3) as usize);
                for row in y..y+h {
                    let start = (row*img.width + x) as usize * 3;
                    data.extend_from_slice(&img.data[start..start+w as usize*3]);
                }
                return ImageBuf::from_data(w, h, data);
            }
            self.gaussian_component(img, sigma, Some(&mut planes), core)
        }))
    }
    fn gaussian_blur_multi(&self, img: &ImageBuf, sigmas: &[f32]) -> Vec<ImageBuf> {
        if sigmas.is_empty() {
            return Vec::new();
        }
        self.gaussian_blur_multi_gpu(img, sigmas)
    }
    fn table_lookup(&self, img: &ImageBuf, table_x: &[f32], table_y: &[[f32; 3]]) -> ImageBuf {
        let fallback = || self.fallback_cpu().table_lookup(img, table_x, table_y);
        if !self.admits_rgb(img, true) { return fallback(); }
        let n_pixels = img.pixel_count() as u32;
        let k = table_x.len() as u32;
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            n_pixels: u32,
            k: u32,
            _pad: [u32; 2],
        }
        let params = Params {
            n_pixels,
            k,
            _pad: [0; 2],
        };
        // Flatten row-major [k][3] — matches the shader's table_y layout.
        let table_y_flat: Vec<f32> = table_y.iter().flat_map(|r| r.iter().copied()).collect();
        let input_f32 = scalars_to_f32(&img.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];
        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/table_lookup.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(table_x)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&table_y_flat)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            4,
        ) else { return fallback(); };
        ImageBuf::from_data(img.width, img.height, f32_to_scalars(result))
    }
    fn lut3d_interp(&self, img: &ImageBuf, lut: &Lut3D) -> ImageBuf {
        let fallback = || self.fallback_cpu().lut3d_interp(img, lut);
        if !self.admits_rgb(img, true) { return fallback(); }
        let n_pixels = img.pixel_count() as u32;
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            n_pixels: u32,
            size: u32,
            _pad: [u32; 2],
        }
        let params = Params {
            n_pixels,
            size: lut.size as u32,
            _pad: [0; 2],
        };
        let input_f32 = scalars_to_f32(&img.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];
        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/lut3d_interp.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&lut.data)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            3,
        ) else { return fallback(); };
        ImageBuf::from_data(img.width, img.height, f32_to_scalars(result))
    }

    fn scan_spectral(
        &self,
        density_cmy: &ImageBuf,
        channel_density: &[[f64; 3]],
        base_density: &[f64],
        illuminant: &[f64],
        normalization: f64,
        cat: &[[f64; 3]; 3],
        xyz_to_rgb: &[[f64; 3]; 3],
    ) -> ImageBuf {
        let fallback = || self.fallback_cpu().scan_spectral(density_cmy, channel_density, base_density, illuminant, normalization, cat, xyz_to_rgb);
        if !self.admits_rgb(density_cmy, true) { return fallback(); }
        // GPU live-preview path collapses CAT and XYZ→RGB into a single
        // matrix — small precision drop acceptable for preview, matches
        // the same trade-off as `hanatos2025_rgb_to_raw`.
        let combined: [[f64; 3]; 3] = {
            let mut out = [[0.0f64; 3]; 3];
            for i in 0..3 {
                for j in 0..3 {
                    out[i][j] = xyz_to_rgb[i][0] * cat[0][j]
                        + xyz_to_rgb[i][1] * cat[1][j]
                        + xyz_to_rgb[i][2] * cat[2][j];
                }
            }
            out
        };
        let xyz_to_rgb = &combined;
        let n_wl = channel_density.len();
        let n_pixels = density_cmy.pixel_count() as u32;

        // Pack uniform params — mat3x3 in WGSL std140 is 3 columns of vec4.
        // GPU shaders are f32-only: cast precision-preserved inputs at the shader boundary.
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            n_wavelengths: u32,
            normalization: f32,
            col0: [f32; 4],
            col1: [f32; 4],
            col2: [f32; 4],
            bw: [f32; 4],
            media: [f32; 4], // x: 0 spectral, 1 logRGB, 2 negative density
            negative_min: [f32; 4],
            negative_range: [f32; 4],
            negative_gamma: [f32; 4],
        }

        let params = Params {
            width: density_cmy.width,
            height: density_cmy.height,
            n_wavelengths: n_wl as u32,
            normalization: normalization as f32,
            col0: [
                xyz_to_rgb[0][0] as f32,
                xyz_to_rgb[1][0] as f32,
                xyz_to_rgb[2][0] as f32,
                0.0,
            ],
            col1: [
                xyz_to_rgb[0][1] as f32,
                xyz_to_rgb[1][1] as f32,
                xyz_to_rgb[2][1] as f32,
                0.0,
            ],
            col2: [
                xyz_to_rgb[0][2] as f32,
                xyz_to_rgb[1][2] as f32,
                xyz_to_rgb[2][2] as f32,
                0.0,
            ],
            // Standalone scan path carries no B&W remap (the resident chain
            // is the only caller that sets it). Identity / disabled.
            // w=1: skip the shader clamp — the per-stage CPU callers
            // (glare, gamut compression, blur/unsharp) expect the
            // unclamped scan RGB, exactly like `scan_spectral_cpu` returns;
            // the final encode+clip happens at the end of the scanning stage.
            bw: [1.0, 0.0, 0.0, 1.0],
            media: [0.;4],
            negative_min: [0.;4],
            negative_range: [1.;4],
            negative_gamma: [1.;4],
        };

        // GPU shaders are f32-only — narrow f64 inputs at the shader boundary.
        // Metal's compiler runs fast-math (no-NaN assumption), so we sanitize CPU-side:
        // any wavelength with a NaN input has its `base_density` bumped to +1000 so
        // `pow(10, -d) ≈ 0`, zeroing that wavelength's contribution exactly the same
        // way Python's `density_to_light` zeros NaN-bearing wavelengths.
        let (cd_flat, mut bd) = sanitize_spectral_inputs(channel_density, base_density, n_wl);
        let illu_f32: Vec<f32> = illuminant.iter().map(|&v| v as f32).collect();
        bd.resize(n_wl, 0.0);
        let input_f32 = scalars_to_f32(&density_cmy.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];

        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/scan_spectral.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&cd_flat)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&bd)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&illu_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&spektrafilm_math::spectral::CMF_X)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&spektrafilm_math::spectral::CMF_Y)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&spektrafilm_math::spectral::CMF_Z)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            8, // output buffer index
        ) else { return fallback(); };

        ImageBuf::from_data(
            density_cmy.width,
            density_cmy.height,
            f32_to_scalars(result),
        )
    }

    fn print_spectral(
        &self,
        density_cmy: &ImageBuf,
        channel_density: &[[f64; 3]],
        base_density: &[f64],
        illuminant: &[f64],
        sensitivity: &[[f64; 3]],
        normalization_factor: f64,
        preflash: [f64; 3],
    ) -> ImageBuf {
        let fallback = || self.fallback_cpu().print_spectral(density_cmy, channel_density, base_density, illuminant, sensitivity, normalization_factor, preflash);
        if !self.admits_rgb(density_cmy, true) { return fallback(); }
        let n_wl = channel_density.len();
        let n_pixels = density_cmy.pixel_count() as u32;

        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            n_wavelengths: u32,
            normalization_factor: f32,
            preflash: [f32; 3],
            _pad: f32,
            media: [f32; 4], // x=omitted film, y=fixed paper gray log exposure
            paper_gain: [f32; 4],
        }

        let params = Params {
            width: density_cmy.width,
            height: density_cmy.height,
            n_wavelengths: n_wl as u32,
            normalization_factor: normalization_factor as f32,
            preflash: [preflash[0] as f32, preflash[1] as f32, preflash[2] as f32],
            _pad: 0.0,
            media: [0.;4],
            paper_gain: [1.,1.,1.,0.],
        };

        // GPU shaders are f32-only — narrow f64 inputs at the shader boundary.
        // See `sanitize_spectral_inputs` for the NaN-handling story (Metal fast-math).
        let (cd_flat, mut bd) = sanitize_spectral_inputs(channel_density, base_density, n_wl);
        let sens_flat: Vec<f32> = sensitivity
            .iter()
            .flat_map(|r| r.iter().map(|&v| if v.is_nan() { 0.0 } else { v as f32 }))
            .collect();
        bd.resize(n_wl, 0.0);
        let illu_f32: Vec<f32> = illuminant.iter().map(|&v| v as f32).collect();
        let input_f32 = scalars_to_f32(&density_cmy.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];

        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/print_spectral.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&cd_flat)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&bd)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&illu_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&sens_flat)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            6, // output buffer index
        ) else { return fallback(); };

        ImageBuf::from_data(
            density_cmy.width,
            density_cmy.height,
            f32_to_scalars(result),
        )
    }

    fn hanatos2025_rgb_to_raw(
        &self,
        image: &ImageBuf,
        tc_lut: &spektrafilm_math::spectral::TcLut,
        color_space: &str,
        ref_illuminant: &[f32],
        cat16: bool,
    ) -> ImageBuf {
        let fallback = || self.fallback_cpu().hanatos2025_rgb_to_raw(image, tc_lut, color_space, ref_illuminant, cat16);
        if !self.admits_rgb(image, true) { return fallback(); }
        // GPU live-preview path collapses the two-step CAT02 adaptation
        // into a single matmul — small visible-spectrum precision drop
        // that's acceptable for preview. The CPU path keeps the two-step
        // for export bit-parity with Python.
        let rgb_to_adapted_xyz = spektrafilm_math::spectral::build_rgb_to_adapted_xyz(
            color_space,
            ref_illuminant,
            cat16,
        );
        let rgb_to_adapted_xyz = &rgb_to_adapted_xyz;
        let n_pixels = image.pixel_count() as u32;
        let lut_size = tc_lut.size as u32;

        // Pack uniform: mat3x3 in std140 = 3 vec4 columns. f32 only on GPU.
        // WGSL columns are read as columns of the matrix; storing row-major as
        // [col[0], col[1], col[2]] where col[j][i] = mat[i][j].
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            lut_size: u32,
            _pad: u32,
            col0: [f32; 4],
            col1: [f32; 4],
            col2: [f32; 4],
        }

        let m = rgb_to_adapted_xyz;
        let params = Params {
            width: image.width,
            height: image.height,
            lut_size,
            _pad: 0,
            col0: [m[0][0] as f32, m[1][0] as f32, m[2][0] as f32, 0.0],
            col1: [m[0][1] as f32, m[1][1] as f32, m[2][1] as f32, 0.0],
            col2: [m[0][2] as f32, m[1][2] as f32, m[2][2] as f32, 0.0],
        };

        // TC LUT data is f64 on disk; narrow to f32 at the GPU boundary.
        let tc_lut_f32 = front::pack_tc_rgb(&tc_lut.data);
        let input_f32 = scalars_to_f32(&image.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];

        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/hanatos2025_rgb_to_raw.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&tc_lut_f32)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            3, // output buffer index
        ) else { return fallback(); };

        ImageBuf::from_data(image.width, image.height, f32_to_scalars(result))
    }

    fn density_curve_interp(
        &self,
        log_raw: &ImageBuf,
        log_exposure: &[f64],
        density_curves: &[[f64; 3]],
        gamma_factor: f64,
    ) -> ImageBuf {
        let fallback = || self.fallback_cpu().density_curve_interp(log_raw, log_exposure, density_curves, gamma_factor);
        if !self.admits_rgb(log_raw, true) { return fallback(); }
        let n_pixels = log_raw.pixel_count() as u32;
        let k = log_exposure.len() as u32;

        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            k: u32,
            uniform_grid: u32,
            gamma_inv: [f32; 3],
            _pad: f32,
        }
        // Detect uniformly-spaced log_exposure (typical case) to use the fast path.
        let uniform = is_uniform(log_exposure);
        let gamma_inv = if gamma_factor.abs() > 1e-12 {
            (1.0 / gamma_factor) as f32
        } else {
            1.0
        };
        let params = Params {
            width: log_raw.width,
            height: log_raw.height,
            k,
            uniform_grid: if uniform { 1 } else { 0 },
            gamma_inv: [gamma_inv; 3],
            _pad: 0.0,
        };

        let log_exp_f32: Vec<f32> = log_exposure.iter().map(|&v| v as f32).collect();
        let curves_f32: Vec<f32> = density_curves
            .iter()
            .flat_map(|r| r.iter().map(|&v| if v.is_nan() { 0.0 } else { v as f32 }))
            .collect();
        let input_f32 = scalars_to_f32(&log_raw.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];

        let Some(result) = self.try_dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&log_exp_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&curves_f32)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            4, // output buffer index
        ) else { return fallback(); };

        ImageBuf::from_data(log_raw.width, log_raw.height, f32_to_scalars(result))
    }

    fn try_run_film_chain(&self, params: &crate::FilmChainParams<'_>) -> Option<ImageBuf> {
        if !self.is_healthy() { return None; }
        self.run_film_chain_controlled(params, &mut || true)
    }

    fn reset_thread_resident_progress(&self) {
        THREAD_RESIDENT_PROGRESS.with(|v| v.set(None));
        THREAD_RESIDENT_FAILURE.with(|v| v.set(None));
    THREAD_WAIT_SNAPSHOT.with(|v| v.set(None));
    }

    fn try_run_film_chain_controlled(&self, params: &crate::FilmChainParams<'_>,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf> {
        if !self.is_healthy() { return None; }
        self.run_film_chain_controlled(params, checkpoint)
    }

    fn try_run_film_chain_capture_controlled(&self, params: &crate::FilmChainParams<'_>,
        capture: &mut crate::FilmDensityCapture, checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf> {
        capture.result = None;
        if !self.is_healthy() { return None; }
        self.run_film_chain_capture_controlled(params, Some(capture), checkpoint)
    }

    fn try_quick_chain(&self, p: &crate::FilmChainParams<'_>,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<(ImageBuf, crate::QuickCapture)> {
        if !self.is_healthy() || p.image.f32_data().is_none() || cfg!(feature = "resource-audit") {
            return None;
        }
        let mut taps = crate::QuickCapture::default();
        let rgb = self.run_chain_f32::<false>(p, None, None, None, checkpoint, None, None, Some(&mut taps))?;
        if !checkpoint() || !crate::finite_f32(&rgb.data) { return None; }
        Some((ImageBuf::from_data(rgb.width, rgb.height, f32_to_scalars(rgb.data)), taps))
    }

    fn supports_front_boxes(&self) -> bool { true }

    #[cfg(not(feature = "resource-audit"))]
    fn prepare_front_boxes<'a>(&'a self, front: &crate::FrontPass<'a>, factor: u32)
        -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        front::boxes::prepare(self, front, factor, front::boxes::Method::Mean)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn prepare_front_maxima<'a>(&'a self, front: &crate::FrontPass<'a>)
        -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        front::boxes::prepare(self, front, 8, front::boxes::Method::Maxima)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn prepare_front_maximum<'a>(&'a self, front: &crate::FrontPass<'a>)
        -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        front::boxes::prepare(self, front, 8, front::boxes::Method::Maximum)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn prepare_front_exact_boxes<'a>(&'a self, front: &crate::FrontPass<'a>, factor: u32)
        -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        front::boxes::prepare(self, front, factor, front::boxes::Method::Exact)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn prepare_front_boosted_boxes<'a>(&'a self, front: &crate::FrontPass<'a>, factor: u32,
        boost: crate::HighlightBoostGpuParams) -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        front::boxes::prepare(self, front, factor, front::boxes::Method::Boosted(boost))
    }

    #[cfg(not(feature = "resource-audit"))]
    fn prepare_front_max_and_exact_boxes<'a>(&'a self, front: &crate::FrontPass<'a>, factor: u32)
        -> Option<Box<dyn crate::FrontBoxPass + 'a>> {
        front::boxes::prepare(self, front, factor, front::boxes::Method::MaxAndExact)
    }

    fn try_front_boxes(&self, p:&crate::FilmChainParams<'_>, d:u32,
                       checkpoint:&mut dyn FnMut()->bool) -> Option<ImageBuf> {
        if !self.is_healthy() || p.stop_after!=crate::ChainStop::Front
            || p.start_at!=crate::ChainStart::Rgb || !(2..=32).contains(&d) { return None; }
        self.run_film_chain_capture_controlled_impl::<false>(
            p, None, Some(ExportReadback::Boxes(d)), None, checkpoint)
    }

    fn replaying_preview_negative(&self) -> bool {
        preview_tiles::replaying(&self.device)
    }

    fn try_preview_spatial_into(&self, p: &crate::FilmChainParams<'_>, out: &mut crate::PreviewOutput<'_>,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<()> {
        out.supports_original_patch = false;
        if !self.is_healthy() || !p.defer_gamut_to_cpu || preview_tiles::replaying(&self.device)
            || p.image.pixel_count() > 1024 * 1024 || !checkpoint() { return None; }
        let core = out.region_core()?;
        let partial = out.scatter_boxes.then_some(ExportReadback::ScatterBoxes(core));
        let ChainReadback::PreviewWritten { .. } = self.run_chain_io::<false>(
            p, None, partial, None, checkpoint, None, None, Some(out), None, None)? else { return None; };
        checkpoint().then_some(())
    }

    fn try_preview_into(&self, p: &crate::FilmChainParams<'_>, out: &mut crate::PreviewOutput<'_>,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<()> {
        out.supports_original_patch = false;
        if out.scatter_boxes || !self.is_healthy()
            || (p.defer_gamut_to_cpu && !out.input().needs_export_finish())
            || !matches!(p.start_at, crate::ChainStart::Rgb | crate::ChainStart::FilmLog)
            || (p.start_at == crate::ChainStart::FilmLog && preview_tiles::replaying(&self.device))
            || p.stop_after != crate::ChainStop::Full { return None; }
        let mut tile = preview_tiles::Tile::begin(&self.device, p)?;
        let ChainReadback::PreviewWritten { supports_original_patch } = self.run_chain_io::<false>(
            p, None, None, None, checkpoint, None, Some(&mut tile), Some(out), None, None)? else { return None; };
        if !checkpoint() { return None; }
        tile.complete();
        out.supports_original_patch = supports_original_patch;
        Some(())
    }

    fn try_preview_rgb(
        &self, p: &crate::FilmChainParams<'_>, checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<crate::ExportRgb> {
        if !self.is_healthy() || p.image.f32_data().is_none() || p.defer_gamut_to_cpu
            || p.start_at != crate::ChainStart::Rgb || p.stop_after != crate::ChainStop::Full {
            return None;
        }
        let mut tile = preview_tiles::Tile::begin(&self.device, p)?;
        let result = self.run_chain_f32::<false>(p, None, None, None, checkpoint, None, Some(&mut tile), None)?;
        tile.complete();
        Some(result)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn try_export_pending<'a>(
        &'a self, p: &crate::FilmChainParams<'_>, core: [u32; 4],
        input: &crate::ExportInput, checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<crate::ExportSubmission<'a>> {
        self.submit_export_rgb(p, core, input, None, checkpoint)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn try_export_pending_capture<'a>(
        &'a self, p: &crate::FilmChainParams<'_>, core: [u32; 4],
        input: &crate::ExportInput, capture: &crate::FilmDensityCapture,
        checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<crate::ExportSubmission<'a>> {
        self.submit_export_rgb(p, core, input, Some(capture), checkpoint)
    }

    fn try_export_rgb(
        &self, params: &crate::FilmChainParams<'_>, core: [u32; 4], input: &crate::ExportInput,
        mut capture: Option<&mut crate::FilmDensityCapture>,
        checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<crate::ExportRgb> {
        if let Some(tap) = capture.as_deref_mut() { tap.result = None; }
        let (partial, compact) = self.export_window(params, core, capture.is_some())?;
        let (iw, ih) = (params.image.width(), params.image.height());
        let [_, _, w, h] = core;
        let mut rgb = self.run_chain_f32::<false>(
            params, compact, partial, capture, checkpoint, Some(input), None, None)?;
        // A compact pass already checked the whole mapped window before
        // trimming. The other paths still need their output check here.
        if compact.is_none() && !crate::finite_f32(&rgb.data) { return None; }
        if (rgb.width,rgb.height) == (iw,ih) && (w,h) != (iw,ih) {
            let region = FinishRegion { window: [0,0,iw,ih], core };
            (rgb.width, rgb.height) = region.trim(&mut rgb.data);
        }
        ((rgb.width,rgb.height) == (w,h)).then_some(rgb)
    }

    fn try_run_export_tile_controlled(
        &self,
        params: &crate::FilmChainParams<'_>,
        core: [u32; 4],
        mut capture: Option<&mut crate::FilmDensityCapture>,
        checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<ImageBuf> {
        if let Some(tap) = capture.as_deref_mut() { tap.result = None; }
        if !self.is_healthy() { return None; }
        let partial = if params.stop_after==crate::ChainStop::FilmLog {
            let [x,y,w,h]=core;
            if w==0 || h==0 || x.checked_add(w)?>params.image.width()
                || y.checked_add(h)?>params.image.height() || capture.is_some() {return None;}
            Some(ExportReadback::Log(core))
        } else {None};
        self.run_film_chain_capture_controlled_impl::<false>(
            params, FinishRegion::plan(params, core), partial, capture, checkpoint,
        )
    }

    fn resident_chain_applies_post_scan(&self) -> bool {
        true
    }

    fn is_gpu(&self) -> bool {
        true
    }

    fn name(&self) -> &str {
        "wgpu (GPU)"
    }
}

/// Pre-built halation passes — owns the per-sigma kernel buffers, params
/// buffers, and bind groups so they live long enough for the encoder.
///
/// The CPU equivalent is `spektrafilm_model::diffusion::apply_halation_um`.
/// All passes operate on the resident image buffer (passed in as `buf_b`),
/// using `buf_a` as blur intermediate and two newly-allocated buffers
/// `buf_c` / `buf_d` for scatter outputs and the halation accumulator.
#[cfg(feature = "wgpu-backend")]
struct HalationState {
    // Owns all the auxiliary buffers + bind groups; only `encode_passes` is
    // called from the hot path.
    buf_c: AuditBuffer,
    buf_d: AuditBuffer,
    scatter_blurs: Vec<BlurJob>, // [core, tail]
    scatter_mix: Option<DispatchJob>,
    bounce_grid: Option<OriginalBounceGrid>,
    physical_contexts: Vec<BlurWaitContext>,
    halation_blurs: Vec<BlurJob>,          // one per bounce
    halation_accumulate: Vec<Option<DispatchJob>>, // explicit pass only when required
    accumulate_v: Option<CachedPipelineRef>,
    halation_final_add: Option<DispatchJob>,
    halation_renormalize: Option<DispatchJob>,
    halation_finish_log: Option<DispatchJob>,
    deferred_log: Option<AuditBuffer>,
    blur_pipe_h: CachedPipelineRef,
    blur_pipe_v: CachedPipelineRef,
    physical_blur_pipe_h: Option<CachedPipelineRef>,
    physical_blur_pipe_v: Option<CachedPipelineRef>,
    span_count: u32,
}

#[cfg(feature = "wgpu-backend")]
#[path = "wgpu_optical_resample.rs"]
mod optical_resample;
#[cfg(feature = "wgpu-backend")]
use optical_resample::{OpticalResampling, ReductionRun};

#[cfg(any(test, not(any(debug_assertions, feature = "resource-audit"))))]
#[path = "shader_contracts.rs"]
mod shader_contracts;

#[path = "wgpu_spectral.rs"]
mod spectral_tables;
pub(crate) use spectral_tables::ConvertedProfile;
#[cfg(feature = "wgpu-backend")]
use spectral_tables::{Projection, SpectralPass, Spectrum};

#[cfg(feature = "wgpu-backend")]
struct BlurJob {
    resampling: Option<OpticalResampling>,
    _kernel_buf: AuditBuffer,
    _params_buf: AuditBuffer,
    bg_h: AuditBindGroup,
    bg_v: AuditBindGroup,
}

/// Decode only the appended region of the already-completed output map.
fn decode_density_samples(samples: &[crate::FilmDensitySample], bytes: &[u8]) -> Option<Vec<(u32, [f32; 3])>> {
    if bytes.len() != samples.len().checked_mul(12)? { return None; }
    let values: &[f32] = bytemuck::try_cast_slice(bytes).ok()?;
    if values.iter().any(|v| !v.is_finite()) { return None; }
    Some(samples.iter().zip(values.chunks_exact(3))
        .map(|(sample, rgb)| (sample.index, [rgb[0], rgb[1], rgb[2]])).collect())
}

/// Bounded GPU-only pre-grain snapshot, harvested by the REQUIRED output map.
#[cfg(feature = "wgpu-backend")]
struct DensityCaptureState {
    pipeline: CachedPipelineRef,
    bg: AuditBindGroup,
    _offsets: AuditBuffer,
    _params: AuditBuffer,
    gathered: AuditBuffer,
    count: u32,
}
#[cfg(feature = "wgpu-backend")]
impl DensityCaptureState {
    fn new(backend: &WgpuBackend, request: &crate::FilmDensityCapture, width: u32,
        packed_origin: Option<[u32; 3]>, density: &AuditBuffer, pool: bool) -> Option<Self> {
        let count = u32::try_from(request.samples.len()).ok()?;
        let bytes = u64::from(count).checked_mul(12)?;
        let limits = backend.device.limits();
        if bytes > backend.max_storage_buffer_binding_size() || bytes > limits.max_buffer_size
            || count.div_ceil(64) > limits.max_compute_workgroups_per_dimension { return None; }
        let offsets_vec: Vec<u32> = if let Some([ox, oy, cw]) = packed_origin {
            request.samples.iter().map(|s| (s.y - oy) * cw + (s.x - ox)).collect()
        } else {
            request.samples.iter().map(|s| s.y * width + s.x).collect()
        };
        let offsets_bytes: &[u8] = bytemuck::cast_slice(&offsets_vec);
        let offsets = {
            #[cfg(not(feature = "resource-audit"))]
            if pool {
                let buf = export_tiles::acquire(&backend.device, TileSlot::Aux1, &wgpu::BufferDescriptor {
                    label: Some("negative_sample_offsets"),
                    size: (offsets_bytes.len() as u64).next_multiple_of(16),
                    usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
                    mapped_at_creation: false,
                });
                backend.queue.census_write_buffer(&buf, 0, offsets_bytes);
                buf
            } else {
                backend.device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("negative_sample_offsets"), contents: offsets_bytes,
                    usage: wgpu::BufferUsages::STORAGE,
                })
            }
            #[cfg(feature = "resource-audit")]
            {
                let _ = pool;
                backend.device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("negative_sample_offsets"), contents: offsets_bytes,
                    usage: wgpu::BufferUsages::STORAGE,
                })
            }
        };
        let params = backend.device.tile_constant(&wgpu::util::BufferInitDescriptor {
            label: Some("negative_sample_params"), contents: bytemuck::cast_slice(&[count, 0, 0, 0]),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let gathered_desc = wgpu::BufferDescriptor {
            label: Some("negative_samples"), size: bytes,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC, mapped_at_creation: false,
        };
        #[cfg(not(feature = "resource-audit"))]
        let gathered = if pool {
            export_tiles::acquire(&backend.device, TileSlot::Aux2, &gathered_desc)
        } else {
            backend.device.census_create_buffer(&gathered_desc)
        };
        #[cfg(feature = "resource-audit")]
        let gathered = backend.device.census_create_buffer(&gathered_desc);
        let pipeline = backend.cached_pipeline(include_str!("../../spektrafilm-shaders/wgsl/film_density_gather.wgsl"), &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ]);
        let bg = backend.device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("negative_samples"), layout: &pipeline.layout,
            entries: &[
                AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                AuditBindGroupEntry { binding: 1, resource: density.as_entire_binding() },
                AuditBindGroupEntry { binding: 2, resource: offsets.as_entire_binding() },
                AuditBindGroupEntry { binding: 3, resource: gathered.as_entire_binding() },
            ],
        });
        Some(Self { pipeline, bg, _offsets: offsets, _params: params, gathered, count })
    }
    fn encode(&self, encoder: &mut AuditCommandEncoder) {
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("negative_density_gather"), timestamp_writes: None,
            });
            pass.set_pipeline(&self.pipeline.pipeline);
            pass.set_bind_group(0, &self.bg, &[]);
            pass.dispatch_workgroups(self.count.div_ceil(64), 1, 1);
        }
    }
}

#[cfg(feature = "wgpu-backend")]
struct DispatchJob {
    _params_buf: AuditBuffer,
    pipeline: CachedPipelineRef,
    bg: AuditBindGroup,
}

/// Same f64 construction and f32 rounding for resident and directional PSFs,
/// backed by a bounded 64-entry cache so tiled exports/previews avoid repeating
/// exp() and Vec allocations for identical (sigma, radius) pairs.
#[cfg(feature = "wgpu-backend")]
fn physical_fir_kernel(sigma: f32, radius: u32) -> std::sync::Arc<[f32]> {
    static CACHE: std::sync::OnceLock<std::sync::Mutex<Vec<((u32, u32), std::sync::Arc<[f32]>)>>> =
        std::sync::OnceLock::new();
    let clamped = sigma.max(0.01);
    let key = (clamped.to_bits(), radius);
    let cache = CACHE.get_or_init(|| std::sync::Mutex::new(Vec::with_capacity(64)));
    if let Ok(entries) = cache.lock() {
        if let Some((_, weights)) = entries.iter().find(|(k, _)| *k == key) {
            return weights.clone();
        }
    }
    let sigma_f64 = clamped as f64;
    let weights: Vec<f64> = (0..2 * radius + 1).map(|k| {
        let x = k as f64 - radius as f64;
        (-x * x / (2.0 * sigma_f64 * sigma_f64)).exp()
    }).collect();
    let sum: f64 = weights.iter().sum();
    let computed: std::sync::Arc<[f32]> = weights.into_iter().map(|v| (v / sum) as f32).collect();
    if let Ok(mut entries) = cache.lock() {
        if !entries.iter().any(|(k, _)| *k == key) {
            if entries.len() >= 64 {
                entries.remove(0);
            }
            entries.push((key, computed.clone()));
        }
    }
    computed
}

#[cfg(feature = "wgpu-backend")]
fn export_gaussian(sigma: f32, support: u32) -> (u32, u32, f32) {
    // Wide components only. Keep the tent and bilinear support within the
    // original halo. Subtract the variance of the two resampling kernels.
    let d = if sigma >= 12.0 { 4 } else if sigma >= 4.5 { 2 } else { 1 };
    if d == 1 { return (1, support, sigma); }
    let radius = support.saturating_sub(2*d-1) / d;
    let variance = (d*d) as f32 / 3.0 - 1.0/12.0;
    (d, radius, (sigma * sigma - variance).sqrt() / d as f32)
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_halation_state(
    device: &wgpu::Device,
    hp: &crate::HalationGpuParams,
    width: u32,
    height: u32,
    buf_a: &AuditBuffer,
    buf_b: &AuditBuffer,
    backend: &WgpuBackend,
    origin: Option<[u32; 2]>, fast: bool,
    recycle: bool,
    bounce_grid: Option<OriginalBounceGrid>,
    original: bool,
    expansion: Option<[u32; 4]>,
    span: OriginalPointSpan,
    fuse_log: bool,
    skip_final: bool,
    defer_log: bool,
) -> HalationState {
    debug_assert!(bounce_grid.is_none() || (!fast && hp.back_reflection.is_none() && hp.scatter_amount > 0.));
    let n_pixels = (width as usize) * (height as usize);
    let img_bytes = (n_pixels * 3 * 4) as u64;

    let mk_buf = |label: &str| {
        let desc = wgpu::BufferDescriptor {
            label: Some(label), size: img_bytes,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST
                | wgpu::BufferUsages::COPY_SRC,
            mapped_at_creation: false,
        };
        #[cfg(not(feature = "resource-audit"))]
        if recycle {
            let slot = match label {
                "halation_c" => TileSlot::Temp0,
                "halation_d" => TileSlot::Temp1,
                _ => return device.census_create_buffer(&desc),
            };
            let mut desc = desc;
            if matches!(slot, TileSlot::Temp0) && backend.mappable_primary_buffers()
                && export_tiles::preview_constants_active(device) {
                desc.usage |= wgpu::BufferUsages::MAP_READ;
            }
            return export_tiles::acquire(device, slot, &desc);
        }
        #[cfg(feature = "resource-audit")]
        let _ = recycle;
        device.census_create_buffer(&desc)
    };
    let buf_c = mk_buf("halation_c"); // scatter core / blur output
    let buf_d = mk_buf("halation_d"); // scatter tail / accumulator

    let blur_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    let original_fir = bounce_grid.is_some() || !cfg!(feature = "resource-audit");
    let blur_pipe_h = backend.cached_pipeline(
        if original_fir { ORIGINAL_FIR_H }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") }, blur_layout);
    let blur_pipe_v = backend.cached_pipeline(
        if original_fir { ORIGINAL_FIR_V }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") }, blur_layout);

    // Helper: build a single H/V blur job from source → output, using buf_a
    // (the freed RGB upload) as blur scratch (mid).
    let physical_blur_pipe_h = hp.back_reflection.as_ref().map(|_| backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/halation_blur_h.wgsl"), blur_layout));
    let physical_blur_pipe_v = hp.back_reflection.as_ref().map(|_| backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/halation_blur_v.wgsl"), blur_layout));
    let mut accumulate_v = None;
    let mut reductions = ReductionRun::new(backend, original || fast);
    let mut make_blur_job =
        |sigma: f32, src: &AuditBuffer, out: &AuditBuffer, label: &str, full_support: bool, channel: u32, mix: Option<(&AuditBuffer, bool, f32)>| -> BlurJob {
            let blur_pipe_h = if full_support { physical_blur_pipe_h.as_ref().unwrap() } else { &blur_pipe_h };
            let blur_pipe_v = if full_support { physical_blur_pipe_v.as_ref().unwrap() } else { &blur_pipe_v };
            let sigma = sigma.max(0.01);
            let radius = if full_support { crate::back_reflection_fir_radius(sigma).expect("validated physical PSF") } else { fir_blur_radius(sigma) };
            // The reduced image and its two guard cells must still fit in
            // each original axis, including a partial cell at either end.
            let tent = fast && !full_support && width >= 5 && height >= 5;
            let (factor,radius,grid_sigma) = if tent {
                export_gaussian(sigma, radius)
            } else {
                let d = if full_support && origin.is_some() { crate::optical_blur_factor(sigma) } else { 1 };
                (d, radius.div_ceil(d), sigma / d as f32)
            };
            // Scatter feeds every bounce and still covers the entire tile.
            // Keep all reduced cells and guards, clipping only reconstruction
            // into the reflection accumulator after the last spatial tap.
            let window = expansion.filter(|_| mix.is_some()).unwrap_or([0, 0, width, height]);
            let resampling = OpticalResampling::plan(backend, &mut reductions,
                [width, height], origin, factor, window,
                if full_support {channel} else {3}, src, buf_a, out, tent, mix);
            let kernel_f32 = physical_fir_kernel(grid_sigma, radius);
            let [width, height] = resampling.as_ref().map_or([width, height], |r| [r.width, r.height]);
            let blur_src = if resampling.is_some() { out } else { src };

            let fused = mix.filter(|_| resampling.is_none() && !full_support
                && !cfg!(feature = "resource-audit"));
            let mut packed;
            let (kernel, vertical, destination) = if let Some((acc, first, scale)) = fused {
                let pipe = accumulate_v.get_or_insert_with(||
                    backend.cached_pipeline(ORIGINAL_FIR_ACCUMULATE, blur_layout));
                packed = Vec::with_capacity(kernel_f32.len() + 2);
                packed.extend_from_slice(&kernel_f32);
                packed.extend_from_slice(&[scale, if first { 1.0 } else { 0.0 }]);
                (&packed[..], &*pipe, acc)
            } else {
                (&kernel_f32[..], blur_pipe_v, out)
            };
            let kernel_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some(&format!("halation_blur_kernel_{label}")),
                contents: bytemuck::cast_slice(kernel),
                usage: wgpu::BufferUsages::STORAGE,
            });
            #[repr(C)]
            #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
            struct BlurParams {
                width: u32,
                height: u32,
                radius: u32,
                _pad: u32,
            }
            let params = BlurParams {
                width,
                height,
                radius,
                // Physical PSF uses the fourth word for channel metadata.
                // Only ordinary reflection bounces have a mixture target.
                _pad: if mix.is_some() && !full_support {
                    bounce_grid.map_or(0, |grid| grid.origin_xy)
                } else { u32::from(full_support && sigma < 3.0) | (channel << 1) },
            };
            let params_buf = device.tile_uniform(&backend.queue, "halation_blur_params",
                bytemuck::bytes_of(&params));
            let bg_h = device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some(&format!("halation_blur_h_{label}")),
                layout: &blur_pipe_h.layout,
                entries: &[
                    AuditBindGroupEntry {
                        binding: 0,
                        resource: params_buf.as_entire_binding(),
                    },
                    OpticalResampling::horizontal_input(blur_src, resampling.as_ref()),
                    AuditBindGroupEntry {
                        binding: 2,
                        resource: kernel_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 3,
                        resource: buf_a.as_entire_binding(),
                    }, // mid
                ],
            });
            let bg_v = device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some(&format!("halation_blur_v_{label}")),
                layout: &vertical.layout,
                entries: &[
                    AuditBindGroupEntry {
                        binding: 0,
                        resource: params_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 1,
                        resource: buf_a.as_entire_binding(),
                    }, // mid
                    AuditBindGroupEntry {
                        binding: 2,
                        resource: kernel_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 3,
                        resource: destination.as_entire_binding(),
                    },
                ],
            });
            BlurJob {
                resampling,
                _kernel_buf: kernel_buf,
                _params_buf: params_buf,
                bg_h,
                bg_v,
            }
        };

    // ── Scatter blurs (core → buf_c, tail → buf_d) ─────────────────────
    let scatter_blurs = if hp.scatter_amount > 0.0 {
        vec![
            make_blur_job(hp.scatter_core_px, buf_b, &buf_c, "scatter_core", false, 0, None),
            make_blur_job(hp.scatter_tail_px, buf_b, &buf_d, "scatter_tail", false, 0, None),
        ]
    } else {
        Vec::new()
    };

    // ── Scatter mix: result = (1-sa)*result + sa*((1-atw)*core + atw*tail)
    let scatter_mix = (!scatter_blurs.is_empty()).then(|| {
        let scatter_mix_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/scatter_mix.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct ScatterMixParams {
            n_pixels: u32,
            scatter_amount: f32,
            _pad0: u32,
            _pad1: u32,
            // vec4<f32>: per-channel tail weights, .w padding for 16-byte alignment
            tail_weight: [f32; 4],
        }
        let scatter_mix_params = device.tile_uniform(&backend.queue, "halation_scatter_mix_params",
            bytemuck::bytes_of(&ScatterMixParams {
                n_pixels: n_pixels as u32,
                scatter_amount: hp.scatter_amount,
                _pad0: 0,
                _pad1: 0,
                tail_weight: [
                    hp.scatter_tail_weight[0],
                    hp.scatter_tail_weight[1],
                    hp.scatter_tail_weight[2],
                    0.0,
                ],
            }));
        let scatter_mix_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("halation_scatter_mix_bg"),
            layout: &scatter_mix_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: scatter_mix_params.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: buf_c.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: buf_d.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: buf_b.as_entire_binding(),
                },
            ],
        });
        DispatchJob {
            _params_buf: scatter_mix_params,
            pipeline: scatter_mix_pipe,
            bg: scatter_mix_bg,
        }
    });

    // ── Halation bounces ──────────────────────────────────────────────
    let n = if hp.back_reflection.is_some() || hp.halation_amount <= 0.0 { 0 } else { hp.halation_n_bounces as usize };
    // Pre-compute normalized decay weights.
    let mut decay = vec![0.0f32; n];
    for k in 0..n {
        decay[k] = hp.halation_bounce_decay.powi(k as i32);
    }
    let decay_sum: f32 = decay.iter().sum();
    if decay_sum > 0.0 {
        for d in &mut decay {
            *d /= decay_sum;
        }
    }

    let mut physical_contexts = Vec::new();
    let mut halation_blurs = Vec::new();
    let mut halation_accumulate = Vec::new();
    if let Some(components) = hp.back_reflection.as_ref().filter(|_| hp.halation_amount > 0.0) {
        let pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/halation_accumulate.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct ComponentParams { n_pixels: u32, clear_first: u32, _pad: [u32; 2], scale: [f32; 4] }
        for (k, component) in components.iter().enumerate() {
            for c in 0..3 {
                physical_contexts.push(BlurWaitContext { component: k as u32, channel: c as u32, radius: crate::back_reflection_fir_radius(component.sigma_px[c].max(0.01)).expect("validated physical PSF"), width, height, horizontal: None });
                let mut scale = [0.0; 4];
                scale[c] = component.weight[c];
                halation_blurs.push(make_blur_job(component.sigma_px[c], buf_b, &buf_c,
                    &format!("back_reflection_{k}_{c}"), true, c as u32, None));
                let params = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("halation_component_params"),
                    contents: bytemuck::bytes_of(&ComponentParams {
                        n_pixels: n_pixels as u32, clear_first: u32::from(k == 0 && c == 0), _pad: [c as u32, 0], scale,
                    }), usage: wgpu::BufferUsages::UNIFORM,
                });
                let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
                    label: Some("halation_component_bg"), layout: &pipe.layout,
                    entries: &[
                        AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                        AuditBindGroupEntry { binding: 1, resource: buf_c.as_entire_binding() },
                        AuditBindGroupEntry { binding: 2, resource: buf_d.as_entire_binding() },
                    ],
                });
                halation_accumulate.push(Some(DispatchJob { _params_buf: params, pipeline: pipe.clone(), bg }));
            }
        }
    } else if n > 0 {
    // Each bounce blurs buf_b → buf_c at sigma_k, then accumulates into
    // buf_d. First bounce sets `clear_first` so we don't need a separate
    // zero pass.
    let add_scaled_pipe = || backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/add_scaled.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct AddScaledParams {
        n_pixels: u32,
        scale: f32,
        clear_first: u32,
        _pad: u32,
    }

    for (k, &wk) in decay.iter().enumerate() {
        let sigma_k = hp.halation_first_sigma_px * ((k as f32) + 1.0).sqrt();
        halation_blurs.push(make_blur_job(
            sigma_k,
            buf_b,
            &buf_c,
            &format!("bounce_{k}"), false, 0, Some((&buf_d, k == 0, wk)),
        ));

        let blur = halation_blurs.last().unwrap();
        if blur.resampling.as_ref().map_or(!cfg!(feature = "resource-audit"), |r| r.accumulated) {
            halation_accumulate.push(None);
            continue;
        }
        let add_scaled_pipe = add_scaled_pipe();
        let acc_params = device.tile_uniform(&backend.queue, "halation_acc_params",
            bytemuck::bytes_of(&AddScaledParams {
                n_pixels: span.count,
                scale: wk,
                clear_first: if k == 0 { 1 } else { 0 },
                _pad: 0,
            }));
        let acc_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some(&format!("halation_acc_bg_{k}")),
            layout: &add_scaled_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: acc_params.as_entire_binding(),
                },
                span.entry(1, &buf_c),
                span.entry(2, &buf_d),
            ],
        });
        halation_accumulate.push(Some(DispatchJob {
            _params_buf: acc_params,
            pipeline: add_scaled_pipe,
            bg: acc_bg,
        }));
    }

    }

    // Final add: result[c] += a_tot[c] * accumulator[c]. Per-channel
    // because halation_strength varies dramatically across channels
    // (Portra zeros out blue entirely). When non-physical and followed
    // directly by log10, fuse final add + optional renormalize + log10
    // into one DRAM pass (`halation_finish_log.wgsl`).
    let mut deferred_log = (!skip_final
        && fuse_log
        && hp.back_reflection.is_none()
        && !halation_blurs.is_empty())
    .then(|| {
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct FinishLogParams {
            n_pixels: u32,
            renormalize: u32,
            _pad0: u32,
            _pad1: u32,
            scale: [f32; 4],
            inv_factor: [f32; 4],
        }
        let inv = [
            1.0 / (1.0 + hp.halation_a_tot[0]),
            1.0 / (1.0 + hp.halation_a_tot[1]),
            1.0 / (1.0 + hp.halation_a_tot[2]),
            0.0,
        ];
        let params_buf = device.original_constant(original, &wgpu::util::BufferInitDescriptor {
            label: Some("halation_finish_log_params"),
            contents: bytemuck::bytes_of(&FinishLogParams {
                n_pixels: span.count,
                renormalize: u32::from(hp.halation_renormalize),
                _pad0: 0,
                _pad1: 0,
                scale: [
                    hp.halation_a_tot[0],
                    hp.halation_a_tot[1],
                    hp.halation_a_tot[2],
                    0.0,
                ],
                inv_factor: inv,
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        params_buf
    });
    let halation_finish_log = if defer_log { None } else { deferred_log.take().map(|params_buf| {
        let pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/halation_finish_log.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("halation_finish_log_bg"),
            layout: &pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                span.entry(1, &buf_d),
                span.entry(2, buf_b),
            ],
        });
        DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        }
    }) };

    let halation_final_add = (!skip_final && halation_finish_log.is_none() && deferred_log.is_none()
        && !halation_blurs.is_empty()).then(|| {
        let final_add_pipe = backend.cached_pipeline(
            if hp.back_reflection.is_some() { include_str!("../../spektrafilm-shaders/wgsl/halation_final_add.wgsl") }
            else { include_str!("../../spektrafilm-shaders/wgsl/add_scaled_per_channel.wgsl") },
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct AddScaledPerChannelParams {
            n_pixels: u32,
            _pad0: u32,
            _pad1: u32,
            _pad2: u32,
            scale: [f32; 4],
        }
        let final_add_params = device.original_constant(original, &wgpu::util::BufferInitDescriptor {
            label: Some("halation_final_add_params"),
            contents: bytemuck::bytes_of(&AddScaledPerChannelParams {
                n_pixels: span.count,
                _pad0: 0,
                _pad1: 0,
                _pad2: 0,
                scale: [
                    hp.halation_a_tot[0],
                    hp.halation_a_tot[1],
                    hp.halation_a_tot[2],
                    0.0,
                ],
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let final_add_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("halation_final_add_bg"),
            layout: &final_add_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: final_add_params.as_entire_binding(),
                },
                span.entry(1, &buf_d),
                span.entry(2, buf_b),
            ],
        });
        DispatchJob {
            _params_buf: final_add_params,
            pipeline: final_add_pipe,
            bg: final_add_bg,
        }
    });

    // Per-channel renormalize: `result[c] /= 1 + a_tot[c]`. Uses the
    // pre-computed inverse factor passed in `inv_factor.xyz`.
    let halation_renormalize = if halation_final_add.is_some() && hp.halation_renormalize {
        let renorm_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/halation_renormalize.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct RenormParams {
            n_pixels: u32,
            _pad: u32,
            // f32x4: .xyz used, .w padding to align next vec4. Two u32
            // header fields above push this to offset 16, matching the
            // WGSL std140 layout.
            _gap: [u32; 2],
            inv_factor: [f32; 4],
        }
        let inv = [
            1.0 / (1.0 + hp.halation_a_tot[0]),
            1.0 / (1.0 + hp.halation_a_tot[1]),
            1.0 / (1.0 + hp.halation_a_tot[2]),
            0.0,
        ];
        let renorm_params = device.original_constant(original, &wgpu::util::BufferInitDescriptor {
            label: Some("halation_renorm_params"),
            contents: bytemuck::bytes_of(&RenormParams {
                n_pixels: span.count,
                _pad: 0,
                _gap: [0, 0],
                inv_factor: inv,
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let renorm_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("halation_renorm_bg"),
            layout: &renorm_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: renorm_params.as_entire_binding(),
                },
                span.entry(1, buf_b),
            ],
        });
        Some(DispatchJob {
            _params_buf: renorm_params,
            pipeline: renorm_pipe,
            bg: renorm_bg,
        })
    } else {
        None
    };

    HalationState {
        buf_c,
        buf_d,
        scatter_blurs,
        scatter_mix,
        bounce_grid,
        physical_contexts,
        halation_blurs,
        halation_accumulate,
        accumulate_v,
        halation_final_add,
        halation_renormalize,
        halation_finish_log,
        deferred_log,
        blur_pipe_h,
        blur_pipe_v,
        physical_blur_pipe_h,
        physical_blur_pipe_v,
        span_count: span.count,
    }
}

#[cfg(feature = "wgpu-backend")]
impl HalationState {
    /// Keep the 128 Mi-sample budget even when five blur jobs share one
    /// submission. Include rounded FIR groups, the entire camera/front at
    /// most once, every materialized resample, scatter mix and log pack.
    /// Each set bit requires a fence *after* that complete H/V pair.
    fn prefix_fences(&self, groups: (u32, u32), pixels: u32, camera: bool, front: bool) -> u8 {
        const LIMIT: u64 = 128 << 20;
        let full = u64::from(groups.0) * u64::from(groups.1) * 256;
        if full > 2 << 20 || !self.physical_contexts.is_empty() { return u8::MAX; }
        let mut cost = full * if camera { 12 } else if front { 6 } else { 0 };
        let pack = u64::from(pixels.div_ceil(256)) * 256 * 3;
        let mut mask = 0;
        let scatter = self.scatter_blurs.len();
        let jobs = self.scatter_blurs.iter().chain(&self.halation_blurs);
        let n = scatter + self.halation_blurs.len();
        debug_assert!(n <= 5);
        for (i, job) in jobs.enumerate() {
            let mut grid = groups;
            let mut work = 0u64;
            if let Some(r) = &job.resampling {
                grid = (r.width.div_ceil(16), r.height.div_ceil(16));
                work += r.traffic();
            } else if i >= scatter {
                // V accumulates directly into D. Include its optional read.
                work += full;
            }
            // Each 128-lane group covers 32x16 outputs. Each lane reads
            // taps+3 RGB vectors and stores four results, on each axis.
            let blocks = u64::from(grid.0.div_ceil(2)) * u64::from(grid.1);
            work += blocks * 128 * 2 * (job._kernel_buf.size() / 4 + 7);
            // Mix runs after the last scatter fence, before the first
            // bounce. Assign it to that bounce or to the final log pack.
            if i == scatter && scatter != 0 { work += full * 4; }
            if i + 1 == n {
                if n == scatter { work += full * 4; }
                work += pack;
            }
            if i != 0 && cost + work > LIMIT {
                mask |= 1 << (i - 1);
                cost = 0;
            }
            cost += work;
        }
        mask
    }

    #[allow(clippy::too_many_arguments)]
    fn encode_passes_batched(
        &self,
        encoder: &mut AuditCommandEncoder,
        mid: &AuditBuffer,
        n_pixels: u32,
        workgroup_size: u32,
        wg_xy: (u32, u32),
        scatter_only: bool,
        skip_scatter_mix: bool,
        skip_final: bool,
        finish_batch: &mut dyn FnMut(&mut AuditCommandEncoder) -> bool,
    ) -> bool {
        let _ = (&self.buf_c, &self.buf_d); // owned, just keepalive
        let dispatch_blur = |enc: &mut AuditCommandEncoder, job: &BlurJob, index: Option<usize>, output: &AuditBuffer| {
            let bounce = index.is_some();
            let groups = job.reduce(enc, wg_xy);
            let (horizontal, vertical) = self.bounce_grid.zip(index)
                .map_or((groups, groups), |(grid, k)| (grid.horizontal[k], grid.vertical));
            let h = if bounce { self.physical_blur_pipe_h.as_ref().unwrap_or(&self.blur_pipe_h) } else { &self.blur_pipe_h };
            let v = if bounce && job.resampling.is_none() {
                self.accumulate_v.as_ref().or(self.physical_blur_pipe_v.as_ref()).unwrap_or(&self.blur_pipe_v)
            } else if bounce { self.physical_blur_pipe_v.as_ref().unwrap_or(&self.blur_pipe_v) }
            else { &self.blur_pipe_v };
            {
                let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some("halation_blur_h"),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&h.pipeline);
                pass.set_bind_group(0, &job.bg_h, &[]);
                pass.dispatch_workgroups(h.blur_cols(horizontal.0), horizontal.1, 1);
                pass.set_pipeline(&v.pipeline);
                pass.set_bind_group(0, &job.bg_v, &[]);
                pass.dispatch_workgroups(v.blur_cols(vertical.0), vertical.1, 1);
            }
            job.expand(enc, mid, output);
        };
        let dispatch_linear = |enc: &mut AuditCommandEncoder, job: &DispatchJob, count: u32| {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("halation_linear"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&job.pipeline.pipeline);
            pass.set_bind_group(0, &job.bg, &[]);
            pass.dispatch_workgroups(count.div_ceil(workgroup_size), 1, 1);
        };

        // Scatter
        if let Some(mix) = &self.scatter_mix {
            for (index,j) in self.scatter_blurs.iter().enumerate() {
                dispatch_blur(encoder, j, None, if index == 0 { &self.buf_c } else { &self.buf_d });
                if !finish_batch(encoder) { return false; }
            }
            if !skip_scatter_mix {
                dispatch_linear(encoder, mix, n_pixels);
            }
        }

        if scatter_only { return true; }

        // Halation bounces
        for (index, (blur_job, acc_job)) in self
            .halation_blurs
            .iter()
            .zip(self.halation_accumulate.iter()).enumerate()
        {
            THREAD_BLUR_CONTEXT.with(|v| v.set(self.physical_contexts.get(index).copied()));
            dispatch_blur(encoder, blur_job, Some(index), &self.buf_c);
            if let Some(job) = acc_job {
                dispatch_linear(encoder, job, self.span_count);
            }
            let completed = finish_batch(encoder);
            THREAD_BLUR_CONTEXT.with(|v| v.set(None));
            if !completed { return false; }
        }
        if !skip_final {
            if let Some(fused) = &self.halation_finish_log {
                dispatch_linear(encoder, fused, self.span_count);
            } else if let Some(add) = &self.halation_final_add {
                dispatch_linear(encoder, add, self.span_count);
                if let Some(rn) = &self.halation_renormalize {
                    dispatch_linear(encoder, rn, self.span_count);
                }
            }
        }
        true
    }
}

/// A 16×16-workgroup compute pass that writes an `out_w × out_h` image
/// (downsample / upsample).
#[cfg(feature = "wgpu-backend")]
struct GridJob {
    pipeline: CachedPipelineRef,
    bg: AuditBindGroup,
    out_w: u32,
    out_h: u32,
}

/// Pre-built camera diffusion-filter passes for the resident chain. Operates
/// on `buf_b` (raw film exposure, after hanatos / before halation):
/// downsample buf_b → small, blur the small image at each Gaussian component
/// accumulating per-channel, upsample the scattered field, then mix
/// `buf_b = (1-p_s)·buf_b + p_s·scattered`. Owns all scratch buffers so they
/// outlive the encoder. CPU equivalent: `apply_diffusion_filter_blur`.
#[cfg(feature = "wgpu-backend")]
struct DiffusionState {
    small_w: u32,
    small_h: u32,
    n_full: u32,
    n_small: u32,
    // Owned buffers (keepalive for the bind groups + clear/copy targets).
    _small_in: AuditBuffer,
    _small_mid: AuditBuffer,
    _small_out: AuditBuffer,
    small_acc: AuditBuffer,
    _upsampled: AuditBuffer,
    buf_mix: AuditBuffer,
    blur_pipe_h: CachedPipelineRef,
    blur_pipe_v: CachedPipelineRef,
    downsample: GridJob,
    blur_jobs: Vec<BlurJob>,
    accumulate: Vec<DispatchJob>,
    upsample: GridJob,
    mix1: DispatchJob,
    mix2: DispatchJob,
}

#[cfg(feature = "wgpu-backend")]
fn build_diffusion_state(
    device: &wgpu::Device,
    plan: &crate::DiffusionGpuPlan,
    width: u32,
    height: u32,
    buf_b: &AuditBuffer,
    backend: &WgpuBackend,
) -> DiffusionState {
    let small_w = plan.small_w;
    let small_h = plan.small_h;
    let n_full = (width as usize) * (height as usize);
    let n_small = (small_w as usize) * (small_h as usize);
    let full_bytes = (n_full * 3 * 4) as u64;
    let small_bytes = (n_small * 3 * 4) as u64;

    let mk = |label: &str, bytes: u64| {
        device.census_create_buffer(&wgpu::BufferDescriptor {
            label: Some(label),
            size: bytes,
            usage: wgpu::BufferUsages::STORAGE
                | wgpu::BufferUsages::COPY_DST
                | wgpu::BufferUsages::COPY_SRC,
            mapped_at_creation: false,
        })
    };
    let small_in = mk("diff_small_in", small_bytes);
    let small_mid = mk("diff_small_mid", small_bytes);
    let small_out = mk("diff_small_out", small_bytes);
    let small_acc = mk("diff_small_acc", small_bytes);
    let upsampled = mk("diff_upsampled", full_bytes);
    let buf_mix = mk("diff_mix", full_bytes);

    // ── Downsample buf_b → small_in ───────────────────────────────────
    let grid_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct DownParams {
        in_w: u32,
        in_h: u32,
        out_w: u32,
        out_h: u32,
        factor: u32,
        _p0: u32,
        _p1: u32,
        _p2: u32,
    }
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct UpParams {
        in_w: u32,
        in_h: u32,
        out_w: u32,
        out_h: u32,
        inv_factor: f32,
        _p0: u32,
        _p1: u32,
        _p2: u32,
    }
    let down_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/downsample_area.wgsl"),
        grid_layout,
    );
    let down_params = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("diff_down_params"),
        contents: bytemuck::bytes_of(&DownParams {
            in_w: width,
            in_h: height,
            out_w: small_w,
            out_h: small_h,
            factor: plan.d,
            _p0: 0,
            _p1: 0,
            _p2: 0,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let down_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("diff_down_bg"),
        layout: &down_pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: down_params.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: buf_b.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 2,
                resource: small_in.as_entire_binding(),
            },
        ],
    });
    let downsample = GridJob {
        pipeline: down_pipe,
        bg: down_bg,
        out_w: small_w,
        out_h: small_h,
    };

    // ── Per-component blurs (small_in → small_out via small_mid) ──────
    let blur_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    let blur_pipe_h = backend.cached_pipeline(
        if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_H }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") },
        blur_layout,
    );
    let blur_pipe_v = backend.cached_pipeline(
        if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_V }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") },
        blur_layout,
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct BlurParams {
        width: u32,
        height: u32,
        radius: u32,
        _pad: u32,
    }
    let add_pc_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/add_scaled_per_channel.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct AddPcParams {
        n_pixels: u32,
        _p0: u32,
        _p1: u32,
        _p2: u32,
        scale: [f32; 4],
    }

    let mut blur_jobs = Vec::with_capacity(plan.sigmas.len());
    let mut accumulate = Vec::with_capacity(plan.sigmas.len());
    for (i, (&sigma, coeff)) in plan.sigmas.iter().zip(plan.coeffs.iter()).enumerate() {
        let sigma = sigma.max(0.01);
        let radius = fir_blur_radius(sigma);
        let kernel_size = (2 * radius + 1) as usize;
        let two_sigma_sq = 2.0 * (sigma as f64) * (sigma as f64);
        let r_i32 = radius as i32;
        let mut kernel = Vec::with_capacity(kernel_size);
        for k in 0..kernel_size {
            let x = (k as i32 - r_i32) as f64;
            kernel.push((-x * x / two_sigma_sq).exp());
        }
        let ksum: f64 = kernel.iter().sum();
        let kernel_f32: Vec<f32> = kernel.into_iter().map(|v| (v / ksum) as f32).collect();
        let kernel_buf = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(&format!("diff_kernel_{i}")),
            contents: bytemuck::cast_slice(&kernel_f32),
            usage: wgpu::BufferUsages::STORAGE,
        });
        let bp = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(&format!("diff_blur_params_{i}")),
            contents: bytemuck::bytes_of(&BlurParams {
                width: small_w,
                height: small_h,
                radius,
                _pad: 0,
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg_h = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some(&format!("diff_blur_h_{i}")),
            layout: &blur_pipe_h.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: bp.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: small_in.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: kernel_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: small_mid.as_entire_binding(),
                },
            ],
        });
        let bg_v = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some(&format!("diff_blur_v_{i}")),
            layout: &blur_pipe_v.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: bp.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: small_mid.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: kernel_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: small_out.as_entire_binding(),
                },
            ],
        });
        blur_jobs.push(BlurJob {
            resampling: None,
            _kernel_buf: kernel_buf,
            _params_buf: bp,
            bg_h,
            bg_v,
        });

        // Accumulate small_out (per-channel coeff) → small_acc.
        let ap = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(&format!("diff_acc_params_{i}")),
            contents: bytemuck::bytes_of(&AddPcParams {
                n_pixels: n_small as u32,
                _p0: 0,
                _p1: 0,
                _p2: 0,
                scale: [coeff[0], coeff[1], coeff[2], 0.0],
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let abg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some(&format!("diff_acc_bg_{i}")),
            layout: &add_pc_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: ap.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: small_out.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: small_acc.as_entire_binding(),
                },
            ],
        });
        accumulate.push(DispatchJob {
            _params_buf: ap,
            pipeline: add_pc_pipe.clone(),
            bg: abg,
        });
    }

    // ── Upsample small_acc → upsampled (full res) ────────────────────
    let up_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/upsample_bilinear.wgsl"),
        grid_layout,
    );
    let up_params = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("diff_up_params"),
        contents: bytemuck::bytes_of(&UpParams {
            in_w: small_w,
            in_h: small_h,
            out_w: width,
            out_h: height,
            inv_factor: 1.0 / plan.d as f32,
            _p0: 0,
            _p1: 0,
            _p2: 0,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let up_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("diff_up_bg"),
        layout: &up_pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: up_params.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: small_acc.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 2,
                resource: upsampled.as_entire_binding(),
            },
        ],
    });
    let upsample = GridJob {
        pipeline: up_pipe,
        bg: up_bg,
        out_w: width,
        out_h: height,
    };

    // ── Mix: buf_mix = (1-p_s)*buf_b + p_s*upsampled (then copied to buf_b)
    let add_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/add_scaled.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct AddScaledParams {
        n_pixels: u32,
        scale: f32,
        clear_first: u32,
        _pad: u32,
    }
    let mk_add = |label: &str, src: &AuditBuffer, scale: f32, clear: u32| -> DispatchJob {
        let pb = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(label),
            contents: bytemuck::bytes_of(&AddScaledParams {
                n_pixels: n_full as u32,
                scale,
                clear_first: clear,
                _pad: 0,
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some(label),
            layout: &add_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: pb.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: src.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: buf_mix.as_entire_binding(),
                },
            ],
        });
        DispatchJob {
            _params_buf: pb,
            pipeline: add_pipe.clone(),
            bg,
        }
    };
    let mix1 = mk_add("diff_mix1", buf_b, 1.0 - plan.p_s, 1);
    let mix2 = mk_add("diff_mix2", &upsampled, plan.p_s, 0);

    DiffusionState {
        small_w,
        small_h,
        n_full: n_full as u32,
        n_small: n_small as u32,
        _small_in: small_in,
        _small_mid: small_mid,
        _small_out: small_out,
        small_acc,
        _upsampled: upsampled,
        buf_mix,
        blur_pipe_h,
        blur_pipe_v,
        downsample,
        blur_jobs,
        accumulate,
        upsample,
        mix1,
        mix2,
    }
}

#[cfg(feature = "wgpu-backend")]
impl DiffusionState {
    /// Encode the diffusion onto `buf_b` (in place: result copied back).
    fn encode_passes_batched(&self, encoder: &mut AuditCommandEncoder, buf_b: &AuditBuffer,
        finish_batch: &mut dyn FnMut(&mut AuditCommandEncoder) -> bool) -> bool {
        let grid = |g: &GridJob, enc: &mut AuditCommandEncoder| {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("diff_grid"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&g.pipeline.pipeline);
            pass.set_bind_group(0, &g.bg, &[]);
            pass.dispatch_workgroups(g.out_w.div_ceil(16), g.out_h.div_ceil(16), 1);
        };
        let blur_small = |job: &BlurJob, enc: &mut AuditCommandEncoder| {
            let wg = (self.small_w.div_ceil(16), self.small_h.div_ceil(16));
            {
                let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some("diff_blur_h"),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&self.blur_pipe_h.pipeline);
                pass.set_bind_group(0, &job.bg_h, &[]);
                pass.dispatch_workgroups(self.blur_pipe_h.blur_cols(wg.0), wg.1, 1);
            }
            {
                let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some("diff_blur_v"),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&self.blur_pipe_v.pipeline);
                pass.set_bind_group(0, &job.bg_v, &[]);
                pass.dispatch_workgroups(self.blur_pipe_v.blur_cols(wg.0), wg.1, 1);
            }
        };
        let linear = |job: &DispatchJob, n: u32, enc: &mut AuditCommandEncoder| {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("diff_linear"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&job.pipeline.pipeline);
            pass.set_bind_group(0, &job.bg, &[]);
            pass.dispatch_workgroups(n.div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
        };

        // Zero the accumulator (add_scaled_per_channel has no clear).
        encoder.clear_buffer(&self.small_acc, 0, None);
        grid(&self.downsample, encoder);
        for (b, a) in self.blur_jobs.iter().zip(self.accumulate.iter()) {
            blur_small(b, encoder);
            linear(a, self.n_small, encoder);
            if !finish_batch(encoder) { return false; }
        }
        grid(&self.upsample, encoder);
        linear(&self.mix1, self.n_full, encoder);
        linear(&self.mix2, self.n_full, encoder);
        encoder.copy_buffer_to_buffer(&self.buf_mix, 0, buf_b, 0, (self.n_full as u64) * 3 * 4);
        true
    }
}

/// Banded-chain diffusion mix state: owns the uploaded copy of a precomputed
/// whole-frame scattered field plus the params/bind group for one
/// `diffusion_mix_scattered` dispatch on the band's `buf_b`. Built per band
/// (the band height and `band_y0` change); the scattered field upload is the
/// only sizeable cost (~9 MB at 6144×8192 with d=8) and stays on the GPU
/// only for the duration of the band's command buffer.
#[cfg(feature = "wgpu-backend")]
struct DiffusionMixState {
    band_w: u32,
    band_h: u32,
    _scattered_buf: AuditBuffer,
    #[cfg(not(feature = "resource-audit"))]
    resident: bool,
    _params_buf: AuditBuffer,
    bg: AuditBindGroup,
    pipe: CachedPipelineRef,
}

#[cfg(feature = "wgpu-backend")]
fn build_diffusion_mix_state(
    device: &wgpu::Device,
    queue: &wgpu::Queue,
    sc: &crate::DiffusionScatteredGpu<'_>,
    band_w: u32,
    band_h: u32,
    buf_b: &AuditBuffer,
    backend: &WgpuBackend,
    pool: bool, enlarger: bool,
    fused: Option<(&front::FrontKernel, &AuditBuffer)>,
) -> DiffusionMixState {
    let grid_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    let pipe = fused.map_or_else(|| backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/diffusion_mix_scattered.wgsl"),
        grid_layout,
    ), |(front, _)| front.shader.clone());
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct MixParams {
        band_w: u32,
        band_h: u32,
        small_w: u32,
        small_h: u32,
        crop_h: u32,
        band_y0: u32,
        p_s: f32,
        inv_d: f32,
        band_x0: u32,
        crop_x: u32,
        crop_y: u32,
        crop_w: u32,
        // Inclusive bounds of this tile's verified texels, even when the
        // physical buffer is the retained full-field snapshot.
        sample: [u32; 4],
    }
    // Upload only the global bilinear footprint, even when the host retained
    // a whole small field. Row slices avoid a second host crop allocation.
    let crop = crate::DiffusionScatteredGpu::required_crop(sc.small_w, sc.small_h,
        sc.d, sc.band_x0, sc.band_y0, band_w, band_h).expect("validated field footprint");
    #[cfg(not(feature = "resource-audit"))]
    let cached = (pool && backend.mappable_primary_buffers()).then(|| export_tiles::resident_field(device, enlarger, sc, crop)).flatten();
    #[cfg(feature = "resource-audit")]
    let cached: Option<AuditBuffer> = { let _ = enlarger; None };
    let resident = cached.is_some();
    let sample = [crop[0], crop[1], crop[0] + crop[2] - 1, crop[1] + crop[3] - 1];
    let crop = if resident { sc.crop } else { crop };
    let params_buf = device.tile_uniform(queue, "diff_mix_params", bytemuck::bytes_of(&MixParams {
            band_w,
            band_h,
            small_w: sc.small_w,
            small_h: sc.small_h,
            crop_h: crop[3],
            band_y0: sc.band_y0,
            p_s: sc.p_s,
            inv_d: 1.0 / sc.d as f32,
            band_x0: sc.band_x0,
            crop_x: crop[0],
            crop_y: crop[1],
            crop_w: crop[2],
            sample,
        }));
    let scattered_bytes = u64::from(crop[2]) * u64::from(crop[3]) * 12;
    #[cfg(feature = "resource-audit")]
    let _ = pool;
    let scattered_buf = if let Some(cached) = cached { cached } else {
        #[cfg(not(feature = "resource-audit"))]
        let pooled = if pool {
            let target = export_tiles::acquire(device, TileSlot::Aux0, &wgpu::BufferDescriptor {
                label: Some("diff_mix_scattered"),
                size: scattered_bytes,
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            });
            if crop == sc.crop {
                queue.census_write_buffer(&target, 0, bytemuck::cast_slice(sc.field));
            } else if let Some(size) = std::num::NonZeroU64::new(scattered_bytes)
                && let Some(mut view) = queue.write_buffer_with(&target, 0, size)
            {
                THREAD_WRITES.with(|v| v.set(v.get().wrapping_add(1)));
                let stride = crop[2] as usize * 12;
                for (row, dst) in view.chunks_exact_mut(stride).enumerate() {
                    let first = (((crop[1] - sc.crop[1]) as usize + row) * sc.crop[2] as usize
                        + (crop[0] - sc.crop[0]) as usize) * 3;
                    dst.copy_from_slice(bytemuck::cast_slice(&sc.field[first..first + stride / 4]));
                }
            } else {
                for row in 0..crop[3] {
                    let start = (((crop[1] - sc.crop[1] + row) as usize) * sc.crop[2] as usize
                        + (crop[0] - sc.crop[0]) as usize) * 3;
                    let len = crop[2] as usize * 3;
                    queue.census_write_buffer(&target, u64::from(row) * u64::from(crop[2]) * 12,
                        bytemuck::cast_slice(&sc.field[start..start + len]));
                }
            }
            Some(target)
        } else {
            None
        };
        #[cfg(feature = "resource-audit")]
        let pooled: Option<AuditBuffer> = None;
        if let Some(target) = pooled {
            target
        } else if crop != sc.crop && !cfg!(feature = "resource-audit") {
            // A single contiguous staging region avoids a driver call for every
            // row of a cropped diffusion field. No extra CPU image is retained.
            let stride = crop[2] as usize * 12;
            let target = device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some("diff_mix_scattered"), size: scattered_bytes,
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: true,
            });
            {
                let mut mapped = target.slice(..).get_mapped_range_mut();
                for (row, dst) in mapped.chunks_exact_mut(stride).enumerate() {
                    let first = (((crop[1] - sc.crop[1]) as usize + row) * sc.crop[2] as usize
                        + (crop[0] - sc.crop[0]) as usize) * 3;
                    dst.copy_from_slice(bytemuck::cast_slice(&sc.field[first..first + stride / 4]));
                }
            }
            target.unmap();
            target
        } else {
            let scattered_buf = device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some("diff_mix_scattered"),
                size: scattered_bytes,
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            });
            if crop == sc.crop {
                queue.census_write_buffer(&scattered_buf, 0, bytemuck::cast_slice(sc.field));
            } else {
                for row in 0..crop[3] {
                    let start = (((crop[1] - sc.crop[1] + row) as usize) * sc.crop[2] as usize
                        + (crop[0] - sc.crop[0]) as usize) * 3;
                    let len = crop[2] as usize * 3;
                    queue.census_write_buffer(&scattered_buf, u64::from(row) * u64::from(crop[2]) * 12,
                        bytemuck::cast_slice(&sc.field[start..start + len]));
                }
            }
            scattered_buf
        }
    };
    let bg = if let Some((front, input)) = fused {
        front.bind_with_extras(backend, [band_w, band_h], input, buf_b,
            Some(&params_buf), Some(&scattered_buf))
    } else { device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("diff_mix_bg"),
        layout: &pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: scattered_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 2,
                resource: buf_b.as_entire_binding(),
            },
        ],
    }) };
    DiffusionMixState {
        band_w,
        band_h,
        _scattered_buf: scattered_buf,
        #[cfg(not(feature = "resource-audit"))]
        resident,
        _params_buf: params_buf,
        bg,
        pipe,
    }
}

#[cfg(feature = "wgpu-backend")]
impl DiffusionMixState {
    /// Encode the upsample+mix dispatch onto `buf_b` (in place).
    fn encode_pass(&self, encoder: &mut AuditCommandEncoder) {
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("diff_mix_scattered"),
            timestamp_writes: None,
        });
        pass.set_pipeline(&self.pipe.pipeline);
        pass.set_bind_group(0, &self.bg, &[]);
        pass.dispatch_workgroups(self.band_w.div_ceil(16), self.band_h.div_ceil(16), 1);
    }
}

#[cfg(feature = "wgpu-backend")]
struct SimpleBlurState {
    _dst: AuditBuffer,
    blur: BlurJob,
    blur_pipe_h: CachedPipelineRef,
    blur_pipe_v: CachedPipelineRef,
    n_bytes: u64,
}

#[cfg(feature = "wgpu-backend")]
fn build_simple_blur_state(
    device: &wgpu::Device,
    sigma: f32,
    width: u32,
    height: u32,
    src: &AuditBuffer,
    mid: &AuditBuffer,
    label: &str,
    backend: &WgpuBackend,
) -> SimpleBlurState {
    let n_bytes = (width as u64) * (height as u64) * 3 * 4;
    let dst = device.census_create_buffer(&wgpu::BufferDescriptor {
        label: Some(&format!("{label}_blur_dst")),
        size: n_bytes,
        usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
        mapped_at_creation: false,
    });

    let blur_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    let blur_pipe_h = backend.cached_pipeline(
        if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_H }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") },
        blur_layout,
    );
    let blur_pipe_v = backend.cached_pipeline(
        if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_V }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") },
        blur_layout,
    );

    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct BlurParams {
        width: u32,
        height: u32,
        radius: u32,
        _pad: u32,
    }
    let sigma = sigma.max(0.01);
    let radius = fir_blur_radius(sigma);
    let kernel_size = (2 * radius + 1) as usize;
    let two_sigma_sq = 2.0 * (sigma as f64) * (sigma as f64);
    let r_i32 = radius as i32;
    let mut kernel = Vec::with_capacity(kernel_size);
    for k in 0..kernel_size {
        let x = (k as i32 - r_i32) as f64;
        kernel.push((-x * x / two_sigma_sq).exp());
    }
    let ksum: f64 = kernel.iter().sum();
    let kernel_f32: Vec<f32> = kernel.into_iter().map(|v| (v / ksum) as f32).collect();
    let kernel_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
        label: Some(&format!("{label}_blur_kernel")),
        contents: bytemuck::cast_slice(&kernel_f32),
        usage: wgpu::BufferUsages::STORAGE,
    });
    let params_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
        label: Some(&format!("{label}_blur_params")),
        contents: bytemuck::bytes_of(&BlurParams {
            width,
            height,
            radius,
            _pad: 0,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg_h = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some(&format!("{label}_blur_h_bg")),
        layout: &blur_pipe_h.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: src.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 2,
                resource: kernel_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 3,
                resource: mid.as_entire_binding(),
            },
        ],
    });
    let bg_v = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some(&format!("{label}_blur_v_bg")),
        layout: &blur_pipe_v.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: mid.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 2,
                resource: kernel_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 3,
                resource: dst.as_entire_binding(),
            },
        ],
    });

    SimpleBlurState {
        _dst: dst,
        blur: BlurJob {
            resampling: None,
            _kernel_buf: kernel_buf,
            _params_buf: params_buf,
            bg_h,
            bg_v,
        },
        blur_pipe_h,
        blur_pipe_v,
        n_bytes,
    }
}

#[cfg(feature = "wgpu-backend")]
impl SimpleBlurState {
    fn encode_passes(
        &self,
        encoder: &mut AuditCommandEncoder,
        wg_xy: (u32, u32),
        dst_main: &AuditBuffer,
    ) {
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("simple_blur_h"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&self.blur_pipe_h.pipeline);
            pass.set_bind_group(0, &self.blur.bg_h, &[]);
            pass.dispatch_workgroups(self.blur_pipe_h.blur_cols(wg_xy.0), wg_xy.1, 1);
        }
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("simple_blur_v"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&self.blur_pipe_v.pipeline);
            pass.set_bind_group(0, &self.blur.bg_v, &[]);
            pass.dispatch_workgroups(self.blur_pipe_v.blur_cols(wg_xy.0), wg_xy.1, 1);
        }
        encoder.copy_buffer_to_buffer(&self._dst, 0, dst_main, 0, self.n_bytes);
    }
}

#[cfg(feature = "wgpu-backend")]
struct HighlightBoostState {
    _buffers: Vec<AuditBuffer>,
    reductions: Vec<(DispatchJob, u32)>,
    boost: DispatchJob,
    dispatch_values: u32,
}

#[cfg(feature = "wgpu-backend")]
fn highlight_dispatch_values(pixels: u32, headroom_ev: f32) -> u32 {
    // headroom reads and updates all three channels, ordinary boost one value.
    // Both shader uniforms still carry the full interleaved RGB length.
    if headroom_ev != 0. { pixels } else { pixels * 3 }
}

#[cfg(feature = "wgpu-backend")]
fn build_highlight_maximum(
    device: &wgpu::Device,
    maximum: Option<f32>,
    n_values: u32,
    img: &AuditBuffer,
    backend: &WgpuBackend,
) -> (Vec<AuditBuffer>, Vec<(DispatchJob, u32)>) {
    if let Some(maximum) = maximum {
        // The whole-frame prepass already proved this scalar. Never construct
        // the tile-local reduction pipeline, levels or bind groups here.
        let value = device.tile_constant(&wgpu::util::BufferInitDescriptor {
            label: Some("highlight_global_max"), contents: bytemuck::bytes_of(&maximum),
            usage: wgpu::BufferUsages::STORAGE,
        });
        return (vec![value], Vec::new());
    }
    let mut counts = Vec::new();
    let mut values = n_values;
    loop {
        let blocks = values.div_ceil(2048).max(1);
        counts.push(blocks);
        if blocks == 1 {
            break;
        }
        values = blocks;
    }

    let reduce_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/max_reduce.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let buffers: Vec<AuditBuffer> = counts
        .iter()
        .enumerate()
        .map(|(i, &c)| {
            device.census_create_buffer(&wgpu::BufferDescriptor {
                label: Some(&format!("highlight_reduce_{i}")),
                size: (c as u64) * 4,
                usage: wgpu::BufferUsages::STORAGE,
                mapped_at_creation: false,
            })
        })
        .collect();

    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct ReduceParams {
        n_values: u32,
        _pad: [u32; 7],
    }

    let mut reductions = Vec::with_capacity(counts.len());
    for (i, &blocks) in counts.iter().enumerate() {
        let pass_values = if i == 0 { n_values } else { counts[i - 1] };
        let params_buf = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(&format!("highlight_reduce_params_{i}")),
            contents: bytemuck::bytes_of(&ReduceParams {
                n_values: pass_values,
                _pad: [0; 7],
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let input = if i == 0 { img } else { &buffers[i - 1] };
        let output = &buffers[i];
        let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some(&format!("highlight_reduce_bg_{i}")),
            layout: &reduce_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: input.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: output.as_entire_binding(),
                },
            ],
        });
        reductions.push((
            DispatchJob {
                _params_buf: params_buf,
                pipeline: reduce_pipe.clone(),
                bg,
            },
            blocks,
        ));
    }

    (buffers, reductions)
}

#[cfg(feature = "wgpu-backend")]
fn build_highlight_boost_state(
    device: &wgpu::Device,
    hp: &crate::HighlightBoostGpuParams,
    n_pixels: u32,
    img: &AuditBuffer,
    backend: &WgpuBackend,
) -> HighlightBoostState {
    let n_values = n_pixels * 3;
    let (buffers, reductions) = build_highlight_maximum(
        device, hp.max_raw_override, n_values, img, backend);
    let boost_pipe = backend.cached_pipeline(
        if hp.headroom_ev != 0.0 { include_str!("../../spektrafilm-shaders/wgsl/halation_headroom.wgsl") }
        else { include_str!("../../spektrafilm-shaders/wgsl/highlight_boost.wgsl") },
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );

    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct BoostParams {
        n_values: u32,
        boost_ev: f32,
        boost_range: f32,
        protect_ev: f32,
        headroom_ev: f32,
        headroom_from_ev: f32,
        headroom_to_ev: f32,
        _pad: f32,
    }
    let boost_params = device.tile_constant(&wgpu::util::BufferInitDescriptor {
        label: Some("highlight_boost_params"),
        contents: bytemuck::bytes_of(&BoostParams {
            n_values,
            boost_ev: hp.boost_ev,
            boost_range: hp.boost_range,
            protect_ev: hp.protect_ev,
            headroom_ev: hp.headroom_ev,
            headroom_from_ev: hp.headroom_from_ev,
            headroom_to_ev: hp.headroom_to_ev,
            _pad: 0.0,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let final_max = buffers.last().expect("highlight reduction has output");
    let boost_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("highlight_boost_bg"),
        layout: &boost_pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: boost_params.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: final_max.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 2,
                resource: img.as_entire_binding(),
            },
        ],
    });

    HighlightBoostState {
        _buffers: buffers,
        reductions,
        boost: DispatchJob {
            _params_buf: boost_params,
            pipeline: boost_pipe,
            bg: boost_bg,
        },
        dispatch_values: highlight_dispatch_values(n_pixels, hp.headroom_ev),
    }
}

#[cfg(feature = "wgpu-backend")]
impl HighlightBoostState {
    fn encode_passes(&self, encoder: &mut AuditCommandEncoder) {
        for (job, blocks) in &self.reductions {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("highlight_reduce"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&job.pipeline.pipeline);
            pass.set_bind_group(0, &job.bg, &[]);
            pass.dispatch_workgroups(*blocks, 1, 1);
        }
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("highlight_boost"),
            timestamp_writes: None,
        });
        pass.set_pipeline(&self.boost.pipeline.pipeline);
        pass.set_bind_group(0, &self.boost.bg, &[]);
        pass.dispatch_workgroups(self.dispatch_values.div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
    }
}

#[cfg(feature = "wgpu-backend")]
struct InplaceUnaryState {
    job: DispatchJob,
}

#[cfg(feature = "wgpu-backend")]
impl InplaceUnaryState {
    fn encode_passes(&self, encoder: &mut AuditCommandEncoder, n_pixels: u32) {
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("inplace_unary"),
            timestamp_writes: None,
        });
        pass.set_pipeline(&self.job.pipeline.pipeline);
        pass.set_bind_group(0, &self.job.bg, &[]);
        pass.dispatch_workgroups(n_pixels.div_ceil(POINT_WORKGROUP_SIZE), 1, 1);
    }
}

#[cfg(feature = "wgpu-backend")]
fn build_log_to_linear_state(
    device: &wgpu::Device,
    n_pixels: u32,
    scale: f32,
    img: &AuditBuffer,
    backend: &WgpuBackend,
) -> InplaceUnaryState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        n_pixels: u32,
        scale: f32,
        _pad: [u32; 2],
    }
    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/log_to_linear_scaled.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let params_buf = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("print_log_to_linear_params"),
        contents: bytemuck::bytes_of(&Params {
            n_pixels,
            scale,
            _pad: [0; 2],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("print_log_to_linear_bg"),
        layout: &pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: img.as_entire_binding(),
            },
        ],
    });
    InplaceUnaryState {
        job: DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        },
    }
}

#[cfg(feature = "wgpu-backend")]
fn build_linear_to_log_state(
    device: &wgpu::Device,
    n_pixels: u32,
    img: &AuditBuffer,
    backend: &WgpuBackend,
) -> InplaceUnaryState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        n_pixels: u32,
        _pad: [u32; 7],
    }
    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/linear_to_log10_outer.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let params_buf = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("print_linear_to_log_params"),
        contents: bytemuck::bytes_of(&Params {
            n_pixels,
            _pad: [0; 7],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("print_linear_to_log_bg"),
        layout: &pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: img.as_entire_binding(),
            },
        ],
    });
    InplaceUnaryState {
        job: DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        },
    }
}

#[cfg(feature = "wgpu-backend")]
fn build_post_scan_state(
    device: &wgpu::Device,
    n_pixels: u32,
    output_cctf_encoding: bool,
    img: &AuditBuffer,
    backend: &WgpuBackend,
) -> InplaceUnaryState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        n_pixels: u32,
        output_cctf_encoding: u32,
        _pad: [u32; 2],
    }
    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/post_scan.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let params_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
        label: Some("post_scan_params"),
        contents: bytemuck::bytes_of(&Params {
            n_pixels,
            output_cctf_encoding: u32::from(output_cctf_encoding),
            _pad: [0; 2],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("post_scan_bg"),
        layout: &pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: img.as_entire_binding(),
            },
        ],
    });
    InplaceUnaryState {
        job: DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        },
    }
}

/// Compute only the part of a separable blur needed by the retained
/// density. Do not change the sampling phase, kernel or clamp coordinates.
#[cfg(feature = "wgpu-backend")]
struct DirBlur {
    job: BlurJob,
    radius: u32,
    horizontal: (u32, u32),
    vertical: (u32, u32),
}

fn dir_fir_support(sigma: f32, factor: u32) -> (u32, u32) {
    let margin = if factor > 1 { factor + factor / 2 - 1 } else { 0 };
    (fir_blur_radius(sigma).saturating_sub(margin) / factor, margin)
}

#[cfg(feature = "wgpu-backend")]
fn dir_blur_grid(
    window: [u32; 4], grid: [u32; 2], origin: [u32; 2], factor: u32, radius: u32,
) -> (u32, (u32, u32), (u32, u32)) {
    // Bilinear expansion reads the containing cell and at most one
    // neighbour on each side. The reduction still reads the original tile.
    let axis = |start: u32, size: u32, offset: u32, limit: u32| {
        if factor == 1 { return (start, start + size); }
        let first = start + offset % factor;
        ((first / factor).saturating_sub(1), ((first + size).div_ceil(factor) + 1).min(limit))
    };
    let (x, right) = axis(window[0], window[2], origin[0], grid[0]);
    let (y, bottom) = axis(window[1], window[3], origin[1], grid[1]);
    // The H pass must supply every row used by V, including the rounded-up
    // last workgroup. The shader subtracts the same clamped radius from y.
    let cols = (right - x).div_ceil(16);
    let rows = (bottom - y).div_ceil(16);
    let top = y.saturating_sub(radius);
    let end = (y + rows * 16 + radius).min(grid[1]);
    (x | (y << 16), (cols, (end - top).div_ceil(16)), (cols, rows))
}

/// Pre-built DIR coupler passes — owns scratch buffers, kernel buffers,
/// and bind groups so they live for the encoder.
///
/// CPU equivalent: `spektrafilm_model::couplers::apply_density_correction`.
/// Encodes per-pixel matmul → two Gaussian blurs of the correction →
/// weighted lerp via `add_scaled` → in-place subtract from log_raw via
/// `add_scaled(scale=-1)` → re-interpolation of `density_curves_0`.
#[cfg(feature = "wgpu-backend")]
struct DirState {
    _buf_correction: AuditBuffer, // matmul output → final correction (after lerp)
    _buf_gaussian: AuditBuffer,   // core blur output (tail blurs reuse it as temp)
    _buf_mix: AuditBuffer,        // 3-Gaussian exponential-tail mixture accumulator
    matmul: DispatchJob,
    matmul_pixels: u32,
    /// Exponential tail as a sum of 3 Gaussians (the CPU
    /// `exponential_filter_channel` fit). Each blurs buf_correction into
    /// buf_gaussian (a temp), then is folded into buf_mix with its amplitude.
    blur_tail: [DirBlur; 3],
    tail_accumulate: [DispatchJob; 3], // buf_mix (+)= amp_i * buf_gaussian
    blur_gaussian: DirBlur,            // core Gaussian → buf_gaussian
    retained_groups: [u32; 2],
    density_curve_0: DispatchJob, // re-interp density curves
    blur_pipe_h: CachedPipelineRef,
    blur_pipe_v: CachedPipelineRef,
    /// Buffers we own that the bind groups reference (log_exp, curves) —
    /// kept alive for the encoder's lifetime.
    _owned: Vec<AuditBuffer>,
}

#[cfg(feature = "wgpu-backend")]
const DIR_FINISH_WGSL:&str = concat!(
    include_str!("../../spektrafilm-shaders/wgsl/export_dir.wgsl.inc"), "\n",
    include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"));
#[cfg(feature = "wgpu-backend")]
const DIR_DENSITY_MATMUL_WGSL: &str = concat!(
    include_str!("../../spektrafilm-shaders/wgsl/dir_density_matmul.wgsl.inc"), "\n",
    include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"));
#[cfg(feature = "wgpu-backend")]
const FILM_DENSITY_PACK_WGSL: &str = concat!(
    include_str!("../../spektrafilm-shaders/wgsl/film_density_pack.wgsl.inc"), "\n",
    include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"));
// The original lookup source is shared with every density path. Only this
// variant writes B (the later DIR correction still needs the log plane).
fn density_raw_source() -> &'static str {
    static SOURCE: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    SOURCE.get_or_init(|| {
        let mut src = DIR_DENSITY_MATMUL_WGSL.replace(
            "@binding(1) var<storage, read> log_raw:",
            "@binding(1) var<storage, read_write> log_raw:",
        );
        src.push_str(include_str!("../../spektrafilm-shaders/wgsl/density_log.wgsl.inc"));
        src
    })
}

enum DirExposure {
    Log,
    Raw,
    Halo { params: AuditBuffer, accumulator: AuditBuffer },
}

impl WgpuBackend {
    fn density_raw_job(
        &self, span: OriginalPointSpan,
        (params, axis, curves): (&AuditBuffer, &AuditBuffer, &AuditBuffer),
        raw: &AuditBuffer, output: &AuditBuffer, dir: Option<&AuditBuffer>,
        halo: Option<(&AuditBuffer, &AuditBuffer)>,
    ) -> (CachedPipelineRef, AuditBindGroup) {
        use wgpu::BufferBindingType::{Storage, Uniform};
        let r = Storage { read_only: true };
        let rw = Storage { read_only: false };
        let entry = match (halo.is_some(), dir.is_some()) {
            (true, true) => "halo_density_dir",
            (false, true) => "raw_density_dir",
            (true, false) => "halo_density",
            (false, false) => "raw_density",
        };
        let n = if halo.is_some() { 8 } else if dir.is_some() { 6 } else { 5 };
        let pipe = self.cached_entry(entry, density_raw_source(),
            &[Uniform, rw, r, r, rw, Uniform, Uniform, r][..n]);
        // With a halo but no DIR, slot 5 is an unused uniform. A second
        // binding of the existing uniform keeps the layout contiguous.
        let entries = [
            AuditBindGroupEntry { binding: 0, resource: params.as_entire_binding() },
            span.entry(1, raw),
            AuditBindGroupEntry { binding: 2, resource: axis.as_entire_binding() },
            AuditBindGroupEntry { binding: 3, resource: curves.as_entire_binding() },
            span.entry(4, output),
            AuditBindGroupEntry { binding: 5, resource: dir.unwrap_or(params).as_entire_binding() },
            AuditBindGroupEntry { binding: 6, resource: halo.map_or(params, |x| x.0).as_entire_binding() },
            span.entry(7, halo.map_or(raw, |x| x.1)),
        ];
        let bg = self.device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some(entry), layout: &pipe.layout, entries: &entries[..n],
        });
        (pipe, bg)
    }
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_dir_state(
    device: &wgpu::Device,
    dp: &crate::DirCouplersGpuParams<'_>,
    window: [u32; 4],
    span: OriginalPointSpan,
    width: u32,
    height: u32,
    buf_a: &AuditBuffer,
    buf_b: &AuditBuffer,
    backend: &WgpuBackend,
    origin: Option<[u32; 2]>,
    recycle: bool,
    original: bool,
    packed: bool,
    fused_film_curve: Option<(&AuditBuffer, &AuditBuffer, &AuditBuffer)>,
    log_in_a: bool,
    tables: Option<&crate::PreparedGpuTables>,
    exposure: DirExposure,
) -> DirState {
    let n_pixels = (width as usize) * (height as usize);
    let img_bytes = (n_pixels * 3 * 4) as u64;
    let (log_buf, mid_buf, out_buf) = if log_in_a {
        (buf_a, buf_b, buf_b)
    } else {
        (buf_b, buf_a, buf_a)
    };

    let mk_buf = |label: &str| {
        let desc = wgpu::BufferDescriptor {
            label: Some(label), size: img_bytes,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST
                | wgpu::BufferUsages::COPY_SRC,
            mapped_at_creation: false,
        };
        #[cfg(not(feature = "resource-audit"))]
        if recycle {
            let slot = match label {
                "dir_correction" => TileSlot::Temp0,
                "dir_gaussian" => TileSlot::Temp1,
                "dir_mix" => TileSlot::Temp2,
                _ => return device.census_create_buffer(&desc),
            };
            return export_tiles::acquire(device, slot, &desc);
        }
        #[cfg(feature = "resource-audit")]
        let _ = recycle;
        device.census_create_buffer(&desc)
    };
    // buf_correction holds the matmul output, then is overwritten by the
    // tail blur (in-place via the V pass of a separable blur — H and V
    // are separate compute passes so wgpu does NOT see the input/output
    // as aliasing). buf_gaussian holds the first blur's output.
    // buf_mix holds the weighted lerp result that ultimately gets
    // subtracted from log_raw.
    let buf_correction = mk_buf("dir_correction");
    let fuse_log = !matches!(exposure, DirExposure::Log);
    let (buf_gaussian, halo_params) = match exposure {
        DirExposure::Halo { params, accumulator } => (accumulator, Some(params)),
        _ => (mk_buf("dir_gaussian"), None),
    };
    let buf_mix = mk_buf("dir_mix");

    // ── 1. dir_matmul (or fused density_curve_interp + dir_matmul) ────
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct DirMatmulParams {
        n_pixels: u32,
        positive: u32,
        _pad0: u32,
        _pad1: u32,
        density_max: [f32; 4],
        m_row0: [f32; 4],
        m_row1: [f32; 4],
        m_row2: [f32; 4],
    }
    let m = &dp.couplers_matrix_scaled;
    let matmul_params = DirMatmulParams {
        n_pixels: span.count,
        positive: if dp.is_positive { 1 } else { 0 },
        _pad0: 0,
        _pad1: 0,
        density_max: [dp.density_max[0], dp.density_max[1], dp.density_max[2], 0.0],
        m_row0: [m[0][0], m[0][1], m[0][2], 0.0],
        m_row1: [m[1][0], m[1][1], m[1][2], 0.0],
        m_row2: [m[2][0], m[2][1], m[2][2], 0.0],
    };
    let matmul_params_buf = device.tile_uniform(&backend.queue, "dir_matmul_params",
        bytemuck::bytes_of(&matmul_params));
    let mut owned = Vec::new();
    let matmul = if fuse_log {
        let (pipeline, bg) = backend.density_raw_job(
            span, fused_film_curve.expect("raw DIR requires film curves"), log_buf, &buf_correction,
            Some(&matmul_params_buf), halo_params.as_ref().map(|params| (params, &buf_gaussian)),
        );
        if let Some(params) = halo_params { owned.push(params); }
        DispatchJob { _params_buf: matmul_params_buf, pipeline, bg }
    } else if let Some((film_params_buf, film_log_exp_buf, film_curves_buf)) = fused_film_curve {
        let matmul_pipe = backend.cached_entry(
            "density_dir_matmul",
            DIR_DENSITY_MATMUL_WGSL,
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
                wgpu::BufferBindingType::Uniform,
            ],
        );
        let matmul_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("dir_density_matmul_bg"),
            layout: &matmul_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: film_params_buf.as_entire_binding(),
                },
                span.entry(1, log_buf),
                AuditBindGroupEntry {
                    binding: 2,
                    resource: film_log_exp_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: film_curves_buf.as_entire_binding(),
                },
                span.entry(4, &buf_correction),
                AuditBindGroupEntry {
                    binding: 5,
                    resource: matmul_params_buf.as_entire_binding(),
                },
            ],
        });
        // film_bindings owns film_params_buf, film_log_exp_buf, and film_curves_buf
        // for the full run_chain_f32 lifetime (dropped after final GPU readback).
        DispatchJob {
            _params_buf: matmul_params_buf,
            pipeline: matmul_pipe,
            bg: matmul_bg,
        }
    } else {
        let matmul_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/dir_matmul.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let matmul_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("dir_matmul_bg"),
            layout: &matmul_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: matmul_params_buf.as_entire_binding(),
                },
                span.entry(1, buf_a),
                span.entry(2, &buf_correction),
            ],
        });
        DispatchJob {
            _params_buf: matmul_params_buf,
            pipeline: matmul_pipe,
            bg: matmul_bg,
        }
    };

    // ── 2. Two Gaussian blurs of the correction ───────────────────────
    let blur_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    let fast_fir = !cfg!(feature = "resource-audit");
    let blur_pipe_h = backend.cached_pipeline(
        if original || fast_fir { ORIGINAL_FIR_H }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") }, blur_layout);
    let blur_pipe_v = backend.cached_pipeline(
        if original || fast_fir { ORIGINAL_FIR_V }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") }, blur_layout);

    // Buffer reuse scheme (no extra full-frame buffers vs. the old
    // single-Gaussian-tail version):
    //   * buf_correction — matmul output; read as the blur source by every
    //     Gaussian below, then overwritten by the final weighted lerp.
    //   * buf_gaussian  — temp for each of the 3 exponential-tail blurs
    //     (folded into buf_mix before the next overwrites it), then the core
    //     Gaussian blur output.
    //   * buf_mix       — the accumulated 3-Gaussian exponential tail.
    //   * mid_buf       — separable-blur mid scratch (`buf_a` normally, or
    //     `buf_b` when FilmLog input remains directly in `buf_a`).
    let mut reductions = ReductionRun::new(backend, original || origin.is_some());
    let mut make_blur_job =
        |sigma: f32, src: &AuditBuffer, out: &AuditBuffer, label: &str, tail: Option<usize>| -> DirBlur {
            let sigma = sigma.max(0.01);
            let factor = if origin.is_some() { crate::optical_blur_factor(sigma) } else { 1 };
            let (radius, _) = dir_fir_support(sigma, factor);
            let sigma = sigma / factor as f32;
            let resampling = OpticalResampling::plan(backend, &mut reductions,
                [width,height], origin, factor, window, 3,
                src, mid_buf, out, false, tail.map(|i| (&buf_mix, i == 0, TAIL_FIT[i].0)));
            let [width, height] = resampling.as_ref().map_or([width, height], |r| [r.width, r.height]);
            let (origin_xy, horizontal, vertical) = dir_blur_grid(
                window, [width, height], origin.unwrap_or_default(), factor, radius,
            );
            let blur_src = if resampling.is_some() { out } else { src };
            let kernel_f32 = physical_fir_kernel(sigma, radius);

            let kernel_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some(&format!("dir_blur_kernel_{label}")),
                contents: bytemuck::cast_slice(&kernel_f32),
                usage: wgpu::BufferUsages::STORAGE,
            });
            #[repr(C)]
            #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
            struct BlurParams {
                width: u32,
                height: u32,
                radius: u32,
                origin_xy: u32,
            }
            let params = BlurParams {
                width,
                height,
                radius,
                origin_xy,
            };
            let params_buf = device.tile_uniform(&backend.queue, "dir_blur_params",
                bytemuck::bytes_of(&params));
            let bg_h = device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some(&format!("dir_blur_h_{label}")),
                layout: &blur_pipe_h.layout,
                entries: &[
                    AuditBindGroupEntry {
                        binding: 0,
                        resource: params_buf.as_entire_binding(),
                    },
                    OpticalResampling::horizontal_input(blur_src, resampling.as_ref()),
                    AuditBindGroupEntry {
                        binding: 2,
                        resource: kernel_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 3,
                        resource: mid_buf.as_entire_binding(),
                    }, // mid
                ],
            });
            let bg_v = device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some(&format!("dir_blur_v_{label}")),
                layout: &blur_pipe_v.layout,
                entries: &[
                    AuditBindGroupEntry {
                        binding: 0,
                        resource: params_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 1,
                        resource: mid_buf.as_entire_binding(),
                    }, // mid
                    AuditBindGroupEntry {
                        binding: 2,
                        resource: kernel_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 3,
                        resource: out.as_entire_binding(),
                    },
                ],
            });
            let job = BlurJob {
                resampling,
                _kernel_buf: kernel_buf,
                _params_buf: params_buf,
                bg_h,
                bg_v,
            };
            DirBlur { job, radius, horizontal, vertical }
        };
    // ── 2. Exponential tail as a sum of 3 Gaussians ───────────────────
    // CPU `exponential_filter_channel` (spektrafilm-math/gaussian.rs)
    // approximates the isotropic exponential PSF `exp(-r/decay)` with the
    // Python `_EXPONENTIAL_GAUSSIAN_FITS[3]` mixture:
    //     tail = Σᵢ ampᵢ · gaussian_blur(correction, ratioᵢ · tail_px)
    // The amplitudes sum to 0.9999 by design — do NOT renormalize, so the
    // result stays bit-comparable with the CPU reference. All three tail
    // blurs read buf_correction and write buf_gaussian as a temp; each is
    // folded into buf_mix (below) before the next blur overwrites it.
    let blur_tail = [
        make_blur_job(
            TAIL_FIT[0].1 * dp.diffusion_tail_px,
            &buf_correction,
            &buf_gaussian,
            "tail0", Some(0),
        ),
        make_blur_job(
            TAIL_FIT[1].1 * dp.diffusion_tail_px,
            &buf_correction,
            &buf_gaussian,
            "tail1", Some(1),
        ),
        make_blur_job(
            TAIL_FIT[2].1 * dp.diffusion_tail_px,
            &buf_correction,
            &buf_gaussian,
            "tail2", Some(2),
        ),
    ];
    // Core Gaussian of the correction → buf_gaussian. Dispatched AFTER the
    // tail blurs have been accumulated, so reusing buf_gaussian is safe.
    let blur_gaussian = make_blur_job(
        dp.diffusion_size_px,
        &buf_correction,
        &buf_gaussian,
        "gaussian", None,
    );

    // ── 3. add_scaled passes (tail mixture + final lerp + subtract) ────
    let add_scaled_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/add_scaled.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct AddScaledParams {
        n_pixels: u32,
        scale: f32,
        clear_first: u32,
        _pad: u32,
    }
    // dst = (clear_first ? 0 : dst) + scale * src. All src/dst pairs below
    // are distinct buffers, so there is no aliasing.
    let make_add_scaled = |label: &str,
                           scale: f32,
                           clear_first: u32,
                           src: &AuditBuffer,
                           dst: &AuditBuffer|
     -> DispatchJob {
        let params_buf = device.original_constant(original, &wgpu::util::BufferInitDescriptor {
            label: Some(label),
            contents: bytemuck::bytes_of(&AddScaledParams {
                n_pixels: n_pixels as u32,
                scale,
                clear_first,
                _pad: 0,
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some(label),
            layout: &add_scaled_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: src.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: dst.as_entire_binding(),
                },
            ],
        });
        DispatchJob {
            _params_buf: params_buf,
            pipeline: add_scaled_pipe.clone(),
            bg,
        }
    };

    // buf_mix = Σᵢ ampᵢ · tail_blurᵢ  (accumulate the 3-Gaussian tail).
    let tail_accumulate = [
        make_add_scaled("dir_tail_acc0", TAIL_FIT[0].0, 1, &buf_gaussian, &buf_mix),
        make_add_scaled("dir_tail_acc1", TAIL_FIT[1].0, 0, &buf_gaussian, &buf_mix),
        make_add_scaled("dir_tail_acc2", TAIL_FIT[2].0, 0, &buf_gaussian, &buf_mix),
    ];

    let w = dp.diffusion_tail_weight;
    // Final correction = (1-w)·core + w·tail, written into buf_correction
    // (the matmul output is fully consumed by the blurs, so it is free).
    let retained = window[2] * window[3];
    let region = [
        window[1] * width + window[0],
        window[2],
        retained,
        w.to_bits(),
        u32::from(packed),
        0,
        0,
        0,
    ];
    let region_uniform = device.tile_uniform(&backend.queue, "dir_retain", bytemuck::cast_slice(&region));
    let (entry, retained_groups) = region_dispatch(window[2], window[3],
        device.limits().max_compute_workgroups_per_dimension, "finish_dir");
    let density_pipe = backend.cached_entry(entry,
        DIR_FINISH_WGSL,
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Uniform,
        ],
    );
    let log_exp_buf = backend.tables.upload_profile(
        tables, "dir_density_log_exp",
        bytemuck::cast_slice(dp.log_exposure),
        || {
            let log_exp_f32: Vec<f32> = dp.log_exposure.iter().map(|&v| v as f32).collect();
            device.original_constant(original, &wgpu::util::BufferInitDescriptor {
                label: Some("dir_density_log_exp"),
                contents: bytemuck::cast_slice(&log_exp_f32),
                usage: wgpu::BufferUsages::STORAGE,
            })
        },
    );
    let curves_buf = backend.tables.upload_profile(
        tables, "dir_density_curves_0",
        bytemuck::cast_slice(dp.density_curves_0),
        || {
            let curves_f32: Vec<f32> = dp
                .density_curves_0
                .iter()
                .flat_map(|r| r.iter().map(|&v| if v.is_nan() { 0.0 } else { v as f32 }))
                .collect();
            device.original_constant(original, &wgpu::util::BufferInitDescriptor {
                label: Some("dir_density_curves_0"),
                contents: bytemuck::cast_slice(&curves_f32),
                usage: wgpu::BufferUsages::STORAGE,
            })
        },
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct DensityParams {
        width: u32,
        height: u32,
        k: u32,
        uniform_grid: u32,
        gamma_inv: [f32; 3],
        _pad: f32,
    }
    let density_params = DensityParams {
        width,
        height,
        k: dp.log_exposure.len() as u32,
        uniform_grid: if crate::PreparedGpuTables::uniform(tables, dp.log_exposure) { 1 } else { 0 },
        gamma_inv: [(1.0 / dp.gamma_factor) as f32; 3],
        _pad: 0.0,
    };
    let density_params_buf = device.tile_uniform(&backend.queue, "dir_density_params",
        bytemuck::bytes_of(&density_params));
    let density_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("dir_density_bg"),
        layout: &density_pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: density_params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: log_buf.as_entire_binding(),
            }, // input: log_raw
            AuditBindGroupEntry {
                binding: 2,
                resource: log_exp_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 3,
                resource: curves_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 4,
                resource: out_buf.as_entire_binding(),
            }, // output: corrected density_cmy
            AuditBindGroupEntry { binding: 5, resource: buf_gaussian.as_entire_binding() },
            AuditBindGroupEntry { binding: 6, resource: buf_mix.as_entire_binding() },
            AuditBindGroupEntry { binding: 7, resource: region_uniform.as_entire_binding() },
        ],
    });
    // Keep log_exp_buf / curves_buf alive via the DispatchJob's
    // _params_buf isn't ideal — pack them into the state instead.
    let density_curve_0 = DispatchJob {
        _params_buf: density_params_buf,
        pipeline: density_pipe,
        bg: density_bg,
    };

    owned.push(log_exp_buf);
    owned.push(curves_buf);
    owned.push(region_uniform);
    DirState {
        _buf_correction: buf_correction,
        _buf_gaussian: buf_gaussian,
        _buf_mix: buf_mix,
        matmul,
        matmul_pixels: span.count,
        blur_tail,
        tail_accumulate,
        blur_gaussian,
        retained_groups,
        density_curve_0,
        blur_pipe_h,
        blur_pipe_v,
        _owned: owned,
    }
}

/// Group consecutive DIR axes without exceeding `limit` FIR samples per batch.
/// Larger single axes retain independent fences on both sides. The eighth axis
/// is always followed by the DIR retirement fence.
fn dir_fences_with_limit(work: [u64; 8], limit: u64) -> u8 {
    let mut fences = 0;
    let mut total = 0u64;
    for (i, taps) in work.into_iter().enumerate() {
        if i != 0 && total.saturating_add(taps) > limit {
            fences |= 1 << (i - 1);
            total = 0;
        }
        total += taps;
    }
    fences
}

/// Group consecutive DIR axes without exceeding the original compact
/// FIR ceiling. Larger single axes retain independent fences on both
/// sides. The eighth axis is always followed by the DIR retirement fence.
#[cfg(test)]
fn dir_preview_fences(work: [u64; 8]) -> u8 {
    dir_fences_with_limit(work, 64 * 1024 * 1024)
}

#[cfg(feature = "wgpu-backend")]
impl DirState {
    /// Count actual dispatched FIR work, including H support, phase, padding,
    /// bilinear cells and workgroup rounding. The 64 Mi-tap preview ceiling
    /// and 128 Mi-tap export ceiling stay well below the 192 Mi optical TDR bound.
    fn fences_with_limit(&self, limit: u64) -> u8 {
        dir_fences_with_limit(std::array::from_fn(|i| self.axis_work(i)), limit)
    }

    /// Charge the four-output FIR by actual groups (taps+3 reads, 4
    /// stores). DIR uses box reduction, never tent reduction. Its disjoint
    /// cells read each full-resolution pixel once, including partial cells
    /// at either edge. Count the reduction even if an earlier blur already
    /// supplied it, and always charge the entire expansion, including halos.
    fn shared_fir_work(&self, groups: (u32, u32)) -> Option<u64> {
        // Include both half-tiles even when the last one clips.
        let area = |(x,y): (u32, u32)| u64::from(x.div_ceil(2)) * u64::from(y) * 512;
        let full = area(groups);
        if full == 0 || full > 2 * 1024 * 1024 { return None; }
        let mut work = 0u64;
        for (i, blur) in self.blur_tail.iter().chain([&self.blur_gaussian]).enumerate() {
            let words = u64::from(2 * blur.radius + 1) + 3 + 4;
            work += (area(blur.horizontal) + area(blur.vertical)) / 4 * words;
            if let Some(r) = &blur.job.resampling {
                // One reduction read, one reduced store, four bilinear
                // reads and a store. Also charge the previous accumulator
                // read or both sides of the unaccumulated plane copy.
                work += full * (if r.accumulated { 7 } else { 8 })
                    + area((r.width.div_ceil(16), r.height.div_ceil(16)));
                if r.accumulated { continue; }
            }
            if i < 3 { work += full * 3; }
        }
        Some(work)
    }

    fn axis_work(&self, i: usize) -> u64 {
        let blur = self.blur_tail.get(i / 2).unwrap_or(&self.blur_gaussian);
        let (x, y) = if i % 2 == 0 { blur.horizontal } else { blur.vertical };
        u64::from(x) * u64::from(y) * 16 * 16 * u64::from(2 * blur.radius + 1)
    }

    fn encode_passes_batched(
        &self,
        encoder: &mut AuditCommandEncoder,
        mid: &AuditBuffer,
        n_pixels: u32,
        workgroup_size: u32,
        wg_xy: (u32, u32),
        finish_batch: &mut dyn FnMut(&mut AuditCommandEncoder) -> bool,
    ) -> bool {
        let dispatch_linear = |enc: &mut AuditCommandEncoder, job: &DispatchJob, n_pixels: u32| {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("dir_linear"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&job.pipeline.pipeline);
            pass.set_bind_group(0, &job.bg, &[]);
            pass.dispatch_workgroups(n_pixels.div_ceil(workgroup_size), 1, 1);
        };
        let dispatch_blur = |enc: &mut AuditCommandEncoder, blur: &DirBlur,
            finish_batch: &mut dyn FnMut(&mut AuditCommandEncoder) -> bool| -> bool {
            let job = &blur.job;
            job.reduce(enc, wg_xy);
            {
                let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some("dir_blur_h"),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&self.blur_pipe_h.pipeline);
                pass.set_bind_group(0, &job.bg_h, &[]);
                pass.dispatch_workgroups(self.blur_pipe_h.blur_cols(blur.horizontal.0), blur.horizontal.1, 1);
            }
            // Full-resolution DIR can exceed the map deadline when both
            // FIR axes share a batch. Preserve the intermediate on GPU and
            // fence the horizontal axis separately; no radius/math changes.
            if !finish_batch(enc) { return false; }
            {
                let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some("dir_blur_v"),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&self.blur_pipe_v.pipeline);
                pass.set_bind_group(0, &job.bg_v, &[]);
                pass.dispatch_workgroups(self.blur_pipe_v.blur_cols(blur.vertical.0), blur.vertical.1, 1);
            }
            job.expand(enc, mid, &self._buf_gaussian);
            true
        };

        dispatch_linear(encoder, &self.matmul, self.matmul_pixels);
        // Exponential tail: 3 Gaussian blurs of the correction, each folded
        // into the buf_mix accumulator before the next overwrites buf_gaussian.
        for i in 0..3 {
            if !dispatch_blur(encoder, &self.blur_tail[i], finish_batch) { return false; } // buf_correction → buf_gaussian
            if !self.blur_tail[i].job.resampling.as_ref().is_some_and(|r|r.accumulated) { dispatch_linear(encoder, &self.tail_accumulate[i], n_pixels); } // buf_mix (+)= amp_i·buf_gaussian
            if !finish_batch(encoder) { return false; }
        }
        if !dispatch_blur(encoder, &self.blur_gaussian, finish_batch) { return false; } // core: buf_correction → buf_gaussian
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("dir_corrected_density"), timestamp_writes: None,
        });
        pass.set_pipeline(&self.density_curve_0.pipeline.pipeline);
        pass.set_bind_group(0, &self.density_curve_0.bg, &[]);
        pass.dispatch_workgroups(self.retained_groups[0], self.retained_groups[1], 1);
        true
    }
}

/// Pre-built unsharp mask pass — owns the blur and the combine dispatch.
///
/// CPU equivalent: `spektrafilm_model::diffusion::apply_unsharp_mask`.
/// The combine shader writes to a temp buffer (avoids same-pass
/// aliasing); `encode_passes` then `copy_buffer_to_buffer`s the result
/// back into buf_b so the rest of the pipeline doesn't need to know
/// about the temporary.
#[cfg(feature = "wgpu-backend")]
struct UnsharpState {
    blur: BlurJob,
    combine: DispatchJob,
    blur_pipe_h: CachedPipelineRef,
    blur_pipe_v: CachedPipelineRef,
    out_buf: AuditBuffer, // combine target; copied back to buf_b at the end
}

#[cfg(feature = "wgpu-backend")]
fn build_unsharp_state(
    device: &wgpu::Device,
    up: &crate::UnsharpGpuParams,
    width: u32,
    height: u32,
    buf_a: &AuditBuffer,
    buf_b: &AuditBuffer,
    backend: &WgpuBackend,
) -> UnsharpState {
    let n_pixels = (width as usize) * (height as usize);
    let img_bytes = (n_pixels * 3 * 4) as u64;

    // Output buffer for the combine pass. Cleared each render — fine,
    // it's only used between the combine dispatch and the copy_buffer.
    let out_buf = device.census_create_buffer(&wgpu::BufferDescriptor {
        label: Some("unsharp_out"),
        size: img_bytes,
        usage: wgpu::BufferUsages::STORAGE
            | wgpu::BufferUsages::COPY_DST
            | wgpu::BufferUsages::COPY_SRC,
        mapped_at_creation: false,
    });

    // ── Blur (buf_b → buf_a (mid) → out_buf as the blurred destination
    // tmp). We re-use out_buf for two purposes: it first holds the
    // blurred image, then the combine overwrites it with the final
    // sharpened image.
    let blur_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    let blur_pipe_h = backend.cached_pipeline(
        if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_H }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") },
        blur_layout,
    );
    let blur_pipe_v = backend.cached_pipeline(
        if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_V }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") },
        blur_layout,
    );

    let sigma = up.sigma_px.max(0.01);
    let radius = fir_blur_radius(sigma);
    let kernel_size = (2 * radius + 1) as usize;
    let sigma_f64 = sigma as f64;
    let two_sigma_sq = 2.0 * sigma_f64 * sigma_f64;
    let r_i32 = radius as i32;
    let mut kernel = Vec::with_capacity(kernel_size);
    for k in 0..kernel_size {
        let x = (k as i32 - r_i32) as f64;
        kernel.push((-x * x / two_sigma_sq).exp());
    }
    let sum: f64 = kernel.iter().sum();
    let kernel_f32: Vec<f32> = kernel.into_iter().map(|v| (v / sum) as f32).collect();

    let kernel_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
        label: Some("unsharp_blur_kernel"),
        contents: bytemuck::cast_slice(&kernel_f32),
        usage: wgpu::BufferUsages::STORAGE,
    });
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct BlurParams {
        width: u32,
        height: u32,
        radius: u32,
        _pad: u32,
    }
    let params = BlurParams {
        width,
        height,
        radius,
        _pad: 0,
    };
    let params_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
        label: Some("unsharp_blur_params"),
        contents: bytemuck::bytes_of(&params),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    // Need a separate buffer for blur output since out_buf is the
    // combine destination. Use a small fresh allocation.
    let blur_dst = device.census_create_buffer(&wgpu::BufferDescriptor {
        label: Some("unsharp_blur_dst"),
        size: img_bytes,
        usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
        mapped_at_creation: false,
    });
    let bg_h = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("unsharp_blur_h_bg"),
        layout: &blur_pipe_h.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: buf_b.as_entire_binding(),
            }, // src
            AuditBindGroupEntry {
                binding: 2,
                resource: kernel_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 3,
                resource: buf_a.as_entire_binding(),
            }, // mid
        ],
    });
    let bg_v = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("unsharp_blur_v_bg"),
        layout: &blur_pipe_v.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: buf_a.as_entire_binding(),
            }, // mid
            AuditBindGroupEntry {
                binding: 2,
                resource: kernel_buf.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 3,
                resource: blur_dst.as_entire_binding(),
            }, // blurred output
        ],
    });
    let blur = BlurJob {
        resampling: None,
        _kernel_buf: kernel_buf,
        _params_buf: params_buf,
        bg_h,
        bg_v,
    };

    // ── Combine: out = (1+amount)*orig - amount*blurred
    let combine_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/unsharp_combine.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct CombineParams {
        n_pixels: u32,
        amount: f32,
        _pad0: u32,
        _pad1: u32,
    }
    let combine_params = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("unsharp_combine_params"),
        contents: bytemuck::bytes_of(&CombineParams {
            n_pixels: n_pixels as u32,
            amount: up.amount,
            _pad0: 0,
            _pad1: 0,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let combine_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("unsharp_combine_bg"),
        layout: &combine_pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: combine_params.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: buf_b.as_entire_binding(),
            }, // a = original
            AuditBindGroupEntry {
                binding: 2,
                resource: blur_dst.as_entire_binding(),
            }, // b = blurred
            AuditBindGroupEntry {
                binding: 3,
                resource: out_buf.as_entire_binding(),
            }, // out = sharpened
        ],
    });
    let combine = DispatchJob {
        _params_buf: combine_params,
        pipeline: combine_pipe,
        bg: combine_bg,
    };

    // Drop blur_dst's strong ref into UnsharpState via an owned vec.
    // We need to keep it alive for the encoder lifetime; tucking it
    // into the BlurJob is awkward, so use a separate field.
    let mut state = UnsharpState {
        blur,
        combine,
        blur_pipe_h,
        blur_pipe_v,
        out_buf,
    };
    // Leak the blur output into the combine's owned buffers list by
    // creating it inside the state; here we tuck it into a global
    // owner. Simpler: keep it alive via a sidecar field.
    // (Reusing _params_buf would be confusing; just attach as another
    // implicit slot.)
    let _ = blur_dst; // moved into bind groups, lives via wgpu's Arc
    // AuditBuffer is Arc-backed under the hood — the bind groups keep
    // it alive. Nothing to leak here.
    let _ = &mut state;
    state
}

#[cfg(feature = "wgpu-backend")]
impl UnsharpState {
    fn encode_passes(
        &self,
        encoder: &mut AuditCommandEncoder,
        n_pixels: u32,
        workgroup_size: u32,
        wg_xy: (u32, u32),
        buf_b: &AuditBuffer,
        img_bytes: u64,
    ) {
        // Blur H + V.
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("unsharp_blur_h"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&self.blur_pipe_h.pipeline);
            pass.set_bind_group(0, &self.blur.bg_h, &[]);
            pass.dispatch_workgroups(self.blur_pipe_h.blur_cols(wg_xy.0), wg_xy.1, 1);
        }
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("unsharp_blur_v"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&self.blur_pipe_v.pipeline);
            pass.set_bind_group(0, &self.blur.bg_v, &[]);
            pass.dispatch_workgroups(self.blur_pipe_v.blur_cols(wg_xy.0), wg_xy.1, 1);
        }
        // Combine.
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("unsharp_combine"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&self.combine.pipeline.pipeline);
            pass.set_bind_group(0, &self.combine.bg, &[]);
            pass.dispatch_workgroups(n_pixels.div_ceil(workgroup_size), 1, 1);
        }
        // Copy sharpened result back into buf_b so the downstream
        // readback sees it without needing to know we used a temp.
        encoder.copy_buffer_to_buffer(&self.out_buf, 0, buf_b, 0, img_bytes);
    }
}

/// Pre-built glare pass — owns the noise-gen dispatch, optional blur,
/// and the additive RGB apply.
///
/// CPU equivalent:
/// `spektrafilm_model::glare::{compute_random_glare_amount,
/// add_glare_with_amount}`. Operates on buf_b (the RGB output of
/// scan_spectral) in place; the lognormal noise is held in a fresh
/// scratch buffer, blurred via the existing 3-channel separable
/// Gaussian.
#[cfg(feature = "wgpu-backend")]
struct GlareState {
    _scratch: AuditBuffer,
    scalar: bool,
    gen_dispatch: DispatchJob,
    blur: Option<BlurJob>,
    apply_dispatch: DispatchJob,
    blur_pipe_h: CachedPipelineRef,
    blur_pipe_v: CachedPipelineRef,
}

#[cfg(feature = "wgpu-backend")]
fn build_glare_state(
    device: &wgpu::Device,
    gp: &crate::GlareGpuParams,
    width: u32,
    height: u32,
    buf_a: &AuditBuffer,
    buf_b: &AuditBuffer,
    backend: &WgpuBackend,
) -> GlareState {
    build_noise_state(device, gp, width, height, buf_a, buf_b, backend, false, true)
}

#[cfg(feature = "wgpu-backend")]
fn build_noise_state(
    device: &wgpu::Device, gp: &crate::GlareGpuParams, width: u32, height: u32,
    buf_a: &AuditBuffer, buf_b: &AuditBuffer, backend: &WgpuBackend,
    grain_microstructure: bool, monochrome: bool,
) -> GlareState {
    let n_pixels = (width as usize) * (height as usize);
    // The grain path shares this machinery but may carry independent RGB noise.
    let scalar = !grain_microstructure;
    let img_bytes = (n_pixels * if scalar { 4 } else { 12 }) as u64;

    let scratch = device.census_create_buffer(&wgpu::BufferDescriptor {
        label: Some("glare_scratch"),
        size: img_bytes,
        usage: wgpu::BufferUsages::STORAGE
            | wgpu::BufferUsages::COPY_DST
            | wgpu::BufferUsages::COPY_SRC,
        mapped_at_creation: false,
    });

    // ── Noise generation ──────────────────────────────────────────────
    let gen_pipe = backend.cached_pipeline(
        if grain_microstructure { include_str!("../../spektrafilm-shaders/wgsl/grain_clump_gen.wgsl") }
        else { include_str!("../../spektrafilm-shaders/wgsl/glare_gen.wgsl") },
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct GenParams {
        n_pixels: u32,
        base_seed: u32,
        mu: f32,
        sigma: f32,
        // Matches the WGSL `Params.pixel_offset` tail field (struct is
        // 16-byte-rounded, so 3 pad words follow).
        pixel_offset: u32,
        monochrome: u32,
        tile_width: u32,
        full_width: u32,
    }
    let gen_params = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("glare_gen_params"),
        contents: bytemuck::bytes_of(&GenParams {
            n_pixels: n_pixels as u32,
            base_seed: gp.base_seed,
            mu: gp.mu,
            sigma: gp.sigma,
            pixel_offset: gp.pixel_offset,
            monochrome: monochrome as u32,
            tile_width: width,
            full_width: gp.full_width,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let gen_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("glare_gen_bg"),
        layout: &gen_pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: gen_params.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: scratch.as_entire_binding(),
            },
        ],
    });
    let gen_dispatch = DispatchJob {
        _params_buf: gen_params,
        pipeline: gen_pipe,
        bg: gen_bg,
    };

    // ── Optional blur (separable, in place on scratch via buf_a mid) ──
    let blur_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    let blur_pipe_h = backend.cached_pipeline(
        if scalar { include_str!("../../spektrafilm-shaders/wgsl/halation_axis.wgsl") }
        else if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_H }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") },
        blur_layout,
    );
    let blur_pipe_v = backend.cached_pipeline(
        if scalar { include_str!("../../spektrafilm-shaders/wgsl/halation_axis.wgsl") }
        else if !cfg!(feature = "resource-audit") { ORIGINAL_FIR_V }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") },
        blur_layout,
    );
    let blur = if gp.blur_px > 0.0 {
        let sigma = gp.blur_px.max(0.01);
        let radius = fir_blur_radius(sigma);
        let kernel_size = (2 * radius + 1) as usize;
        let sigma_f64 = sigma as f64;
        let two_sigma_sq = 2.0 * sigma_f64 * sigma_f64;
        let r_i32 = radius as i32;
        let mut kernel = Vec::with_capacity(kernel_size);
        for k in 0..kernel_size {
            let x = (k as i32 - r_i32) as f64;
            kernel.push((-x * x / two_sigma_sq).exp());
        }
        let sum: f64 = kernel.iter().sum();
        let kernel_f32: Vec<f32> = kernel.into_iter().map(|v| (v / sum) as f32).collect();

        let kernel_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
            label: Some("glare_blur_kernel"),
            contents: bytemuck::cast_slice(&kernel_f32),
            usage: wgpu::BufferUsages::STORAGE,
        });
        // halation_axis supports clamp edges, identical to the RGB FIR. Its
        // fourth parameter selects direction. RGB uses the first 4 words only.
        let make_params = |horizontal: bool| {
            let words = [width, height, radius, u32::from(scalar && horizontal), 0, 0, 0, 0];
            device.tile_constant(&wgpu::util::BufferInitDescriptor {
                label: Some("glare_blur_params"),
                contents: bytemuck::cast_slice(if scalar { &words[..] } else { &words[..4] }),
                usage: wgpu::BufferUsages::UNIFORM,
            })
        };
        let params_buf = make_params(true);
        let vertical = scalar.then(|| make_params(false));
        let bg_h = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("glare_blur_h_bg"),
            layout: &blur_pipe_h.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: scratch.as_entire_binding(),
                }, // src (read)
                AuditBindGroupEntry {
                    binding: 2,
                    resource: kernel_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: buf_a.as_entire_binding(),
                }, // mid
            ],
        });
        let bg_v = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("glare_blur_v_bg"),
            layout: &blur_pipe_v.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: vertical.as_ref().unwrap_or(&params_buf).as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: buf_a.as_entire_binding(),
                }, // mid (read)
                AuditBindGroupEntry {
                    binding: 2,
                    resource: kernel_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: scratch.as_entire_binding(),
                }, // back into scratch (separate pass — no aliasing)
            ],
        });
        Some(BlurJob {
            resampling: None,
            _kernel_buf: kernel_buf,
            _params_buf: params_buf,
            bg_h,
            bg_v,
        })
    } else {
        None
    };

    // ── Apply: image[c] += glare_amount * rgb_offset[c] ───────────────
    let apply_pipe = backend.cached_pipeline(
        if grain_microstructure { include_str!("../../spektrafilm-shaders/wgsl/grain_clump_apply.wgsl") }
        else { include_str!("../../spektrafilm-shaders/wgsl/glare_apply.wgsl") },
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct ApplyParams {
        n_pixels: u32,
        _pad0: u32,
        _pad1: u32,
        _pad2: u32,
        offset: [f32; 4],
    }
    let apply_params = device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("glare_apply_params"),
        contents: bytemuck::bytes_of(&ApplyParams {
            n_pixels: n_pixels as u32,
            _pad0: 0,
            _pad1: 0,
            _pad2: 0,
            offset: [gp.rgb_offset[0], gp.rgb_offset[1], gp.rgb_offset[2], 0.0],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let apply_bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
        label: Some("glare_apply_bg"),
        layout: &apply_pipe.layout,
        entries: &[
            AuditBindGroupEntry {
                binding: 0,
                resource: apply_params.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 1,
                resource: scratch.as_entire_binding(),
            },
            AuditBindGroupEntry {
                binding: 2,
                resource: buf_b.as_entire_binding(),
            },
        ],
    });
    let apply_dispatch = DispatchJob {
        _params_buf: apply_params,
        pipeline: apply_pipe,
        bg: apply_bg,
    };

    GlareState {
        _scratch: scratch,
        scalar,
        gen_dispatch,
        blur,
        apply_dispatch,
        blur_pipe_h,
        blur_pipe_v,
    }
}

#[cfg(feature = "wgpu-backend")]
impl GlareState {
    fn encode_passes(
        &self,
        encoder: &mut AuditCommandEncoder,
        n_pixels: u32,
        workgroup_size: u32,
        wg_xy: (u32, u32),
    ) {
        // 1. Noise generation.
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("glare_gen"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&self.gen_dispatch.pipeline.pipeline);
            pass.set_bind_group(0, &self.gen_dispatch.bg, &[]);
            pass.dispatch_workgroups(n_pixels.div_ceil(workgroup_size), 1, 1);
        }
        // 2. Optional blur.
        if let Some(b) = &self.blur {
            let wg_xy = if self.scalar { (n_pixels.div_ceil(POINT_WORKGROUP_SIZE), 1) } else { wg_xy };
            {
                let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some("glare_blur_h"),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&self.blur_pipe_h.pipeline);
                pass.set_bind_group(0, &b.bg_h, &[]);
                pass.dispatch_workgroups(self.blur_pipe_h.blur_cols(wg_xy.0), wg_xy.1, 1);
            }
            {
                let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                    label: Some("glare_blur_v"),
                    timestamp_writes: None,
                });
                pass.set_pipeline(&self.blur_pipe_v.pipeline);
                pass.set_bind_group(0, &b.bg_v, &[]);
                pass.dispatch_workgroups(self.blur_pipe_v.blur_cols(wg_xy.0), wg_xy.1, 1);
            }
        }
        // 3. Apply onto buf_b.
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("glare_apply"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&self.apply_dispatch.pipeline.pipeline);
            pass.set_bind_group(0, &self.apply_dispatch.bg, &[]);
            pass.dispatch_workgroups(n_pixels.div_ceil(workgroup_size), 1, 1);
        }
    }
}

/// Pre-built output gamut compression pass — a single per-pixel dispatch
/// in place on `buf_b` (the scan output), between glare and unsharp,
/// matching the CPU scanning order. Owns the uniform + `C_max` table
/// buffers so they outlive the encoder.
///
/// CPU equivalent: `OutputGamutCompress::compress`.
#[cfg(feature = "wgpu-backend")]
struct GamutState {
    _cmax_buf: AuditBuffer,
    params: AuditBuffer,
    standalone: std::cell::OnceCell<(CachedPipelineRef, AuditBindGroup)>,
}

#[cfg(feature = "wgpu-backend")]
fn cam16ucs_neutral_jp(v: f32) -> f32 {
    if v <= 0.0 {
        return 0.0;
    }
    // Exact match to gamut_compress.wgsl constants for neutral rgb = (v, v, v).
    let xyz = [0.9505_f32 * v * 100.0, 1.0_f32 * v * 100.0, 1.0890_f32 * v * 100.0];
    let r = (0.401288 * xyz[0] + 0.650173 * xyz[1] - 0.051461 * xyz[2]) * 1.0228770275;
    let g = (-0.250268 * xyz[0] + 1.204414 * xyz[1] + 0.045854 * xyz[2]) * 0.9852074783;
    let b = (-0.002079 * xyz[0] + 0.048952 * xyz[1] + 0.953127 * xyz[2]) * 0.9285450587;
    let padc = |c: f32| -> f32 {
        let a = (0.6839903846_f32 * c.abs() / 100.0).powf(0.42);
        c.signum() * 400.0 * a / (a + 27.13) + 0.1
    };
    let (pr, pg, pb) = (padc(r), padc(g), padc(b));
    let a_resp = (2.0 * pr + pg + pb / 20.0 - 0.305) * 1.0003040046;
    if a_resp <= 0.0 {
        return 0.0;
    }
    let jj = 100.0 * (a_resp / 37.1690753022_f32).powf(0.69 * 1.9272135955);
    (1.0 + 100.0 * 0.007) * jj / (1.0 + 0.007 * jj)
}

#[cfg(feature = "wgpu-backend")]
fn build_gamut_state(
    device: &wgpu::Device,
    gp: &crate::GamutGpuParams<'_>,
    buf_b: &AuditBuffer,
    n_pixels: u32,
    post_scan_mode: u32,
    backend: &WgpuBackend,
    _tables: Option<&crate::PreparedGpuTables>,
) -> GamutState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct GamutParams {
        n_pixels: u32,
        mode: u32,
        n_l: u32,
        n_h: u32,
        knee: [f32; 4],
        lightness: [f32; 4],
        lspace: [f32; 4],
    }
    let lightness = match gp.lightness {
        Some([t, l, p]) => [t, l, p, 1.0],
        None => [0.0, 1.0, 1.0, 0.0],
    };
    // Exact neutral fast-path ceiling: skips forward+inverse perceptual math for
    // gray pixels (r == g == b in [0, neutral_l_cap]) ONLY when the full shader
    // would take its exact early return (l_unchanged && d_in <= knee.x), guaranteeing
    // 0-ULP parity across all stocks and knee settings.
    let neutral_ok = gp.knee[1] >= gp.knee[0]
        && ((gp.mode == 3 && gp.knee[0] >= 0.15)
            || ((gp.mode == 1 || gp.mode == 2) && gp.knee[0] >= 0.05));
    let neutral_l_cap = if neutral_ok {
        let base_cap: f32 = if gp.mode == 3 { 0.92 } else { 0.98 };
        match gp.lightness {
            None => base_cap,
            Some([t, _, _]) if t <= 0.0 => 0.0,
            Some([t, _, _]) => {
                let target_l = t * gp.l_white;
                if gp.mode == 3 {
                    // Mode 3 always has the same upper bound. The neutral
                    // ceiling depends exclusively on the exact target bits.
                    thread_local! {
                        static LAST_CAP: std::cell::Cell<Option<(u32, f32)>> = const { std::cell::Cell::new(None) };
                    }
                    LAST_CAP.with(|last| {
                        let key = target_l.to_bits();
                        if let Some((_, cap)) = last.get().filter(|(v, _)| *v == key) { return cap; }
                        let mut lo = 0.0_f32;
                        let mut hi = base_cap;
                        for _ in 0..24 {
                            let mid = 0.5 * (lo + hi);
                            if cam16ucs_neutral_jp(mid) <= target_l {
                                lo = mid;
                            } else {
                                hi = mid;
                            }
                        }
                        let cap = (lo * 0.995).min(base_cap);
                        last.set(Some((key, cap)));
                        cap
                    })
                } else {
                    let l_safe = (target_l * 0.995).clamp(0.0, 1.0);
                    (l_safe * l_safe * l_safe).min(base_cap)
                }
            }
        }
    } else {
        0.0
    };
    let params_buf = device.tile_uniform(&backend.queue, "gamut_params",
        bytemuck::bytes_of(&GamutParams {
            n_pixels,
            mode: gp.mode,
            n_l: gp.n_l,
            n_h: gp.n_h,
            knee: [gp.knee[0], gp.knee[1], gp.knee[2], neutral_l_cap],
            lightness,
            lspace: [gp.l_white, gp.l_min, gp.l_max, post_scan_mode as f32],
        }),
    );
    // aces_rgc carries no table — bind a 1-element placeholder (the shader
    // never reads it on that mode; wgpu requires a non-empty binding).
    let cmax_key: &[u8] = if gp.cmax.is_empty() {
        &[0u8; 4]
    } else {
        bytemuck::cast_slice(gp.cmax)
    };
    #[cfg(not(feature = "resource-audit"))]
    let cached = _tables.filter(|t| t.cmax().is_some_and(|c| std::ptr::eq(c, gp.cmax)))
        .and_then(|t| backend.tables.versioned(&["gamut_cmax"], cmax_key, t))
        .map(|(_, b)| b);
    #[cfg(feature = "resource-audit")]
    let cached: Option<AuditBuffer> = None;
    let cmax_buf = cached.unwrap_or_else(|| backend.tables.upload("gamut_cmax", cmax_key, || {
        let cmax_f32: Vec<f32> = if gp.cmax.is_empty() {
            vec![0.0]
        } else {
            gp.cmax.iter().map(|&v| v as f32).collect()
        };
        device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("gamut_cmax"),
            contents: bytemuck::cast_slice(&cmax_f32),
            usage: wgpu::BufferUsages::STORAGE,
        })
    }));
    let state = GamutState { _cmax_buf: cmax_buf, params: params_buf, standalone: Default::default() };
    // Preserve the reference resource lifetime. The normal fused scan
    // avoids compiling or binding this standalone pipeline altogether.
    if cfg!(feature = "resource-audit") { state.binding(backend, buf_b); }
    state
}

impl GamutState {
    fn binding(&self, backend: &WgpuBackend, buf_b: &AuditBuffer) -> &(CachedPipelineRef, AuditBindGroup) {
        self.standalone.get_or_init(|| {
            let pipe = backend.cached_pipeline(
                include_str!("../../spektrafilm-shaders/wgsl/gamut_compress.wgsl"),
                &[
                    wgpu::BufferBindingType::Uniform,
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: false },
                ],
            );
            let bg = backend.device.audit_create_bind_group(&AuditBindGroupDescriptor {
                label: Some("gamut_bg"),
                layout: &pipe.layout,
                entries: &[
                    AuditBindGroupEntry {
                        binding: 0,
                        resource: self.params.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 1,
                        resource: self._cmax_buf.as_entire_binding(),
                    },
                    AuditBindGroupEntry {
                        binding: 2,
                        resource: buf_b.as_entire_binding(),
                    },
                ],
            });
            (pipe, bg)
        })
    }
}

/// Owns the original log-RGB copy for donor grain, including every binding
/// retaining it. One extra interleaved f32 RGB image (12 B/pixel), phase-local.
#[cfg(feature = "wgpu-backend")]
struct NeutralGrainState {
    _original: AuditBuffer,
    fill: DispatchJob,
    restore: DispatchJob,
}
#[cfg(feature = "wgpu-backend")]
fn build_neutral_grain_state(
    device: &wgpu::Device, reference: &crate::NeutralGrainReference,
    width: u32, height: u32, image: &AuditBuffer, backend: &WgpuBackend,
) -> NeutralGrainState {
    let original=device.census_create_buffer(&wgpu::BufferDescriptor {
        label:Some("neutral_grain_original_log_rgb"),
        size:crate::NeutralGrainReference::workspace_bytes(width,height).expect("validated GPU shape"),
        usage:wgpu::BufferUsages::STORAGE, mapped_at_creation:false,
    });
    #[repr(C)]
    #[derive(Copy,Clone,bytemuck::Pod,bytemuck::Zeroable)]
    struct Params {
        n_pixels:u32, restore:u32, _pad:[u32;2],
        density:[f32;4], baseline:[f32;4], amount:f32, _pad2:[f32;3],
    }
    let make=|restore:u32| {
        let pipeline=backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/neutral_grain_residual.wgsl"),
            &[wgpu::BufferBindingType::Uniform,
              wgpu::BufferBindingType::Storage{read_only:false},
              wgpu::BufferBindingType::Storage{read_only:false}],
        );
        let params=device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label:Some("neutral_grain_params"),
            contents:bytemuck::bytes_of(&Params {
                n_pixels:width*height,restore,_pad:[0;2],
                density:[reference.density[0],reference.density[1],reference.density[2],0.],
                baseline:[reference.baseline[0],reference.baseline[1],reference.baseline[2],0.],
                amount:reference.amount,_pad2:[0.;3],
            }), usage:wgpu::BufferUsages::UNIFORM,
        });
        let bg=device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label:Some("neutral_grain_bg"),layout:&pipeline.layout,
            entries:&[
                AuditBindGroupEntry{binding:0,resource:params.as_entire_binding()},
                AuditBindGroupEntry{binding:1,resource:original.as_entire_binding()},
                AuditBindGroupEntry{binding:2,resource:image.as_entire_binding()},
            ],
        });
        DispatchJob{_params_buf:params,pipeline,bg}
    };
    let fill=make(0);let restore=make(1);
    NeutralGrainState{_original:original,fill,restore}
}
#[cfg(feature = "wgpu-backend")]
impl NeutralGrainState {
    fn encode(&self,encoder:&mut AuditCommandEncoder,restore:bool,n_pixels:u32) {
        let job=if restore {&self.restore} else {&self.fill};
        let mut pass=encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label:Some(if restore {"neutral_grain_restore"} else {"neutral_grain_fill"}),
            timestamp_writes:None,
        });
        pass.set_pipeline(&job.pipeline.pipeline);pass.set_bind_group(0,&job.bg,&[]);
        pass.dispatch_workgroups(n_pixels.div_ceil(POINT_WORKGROUP_SIZE),1,1);
    }
}

/// Pre-built grain pass — owns the grain compute bind group plus the
/// optional post-blur pipeline state.
///
/// CPU equivalent: `spektrafilm_model::grain::apply_grain_to_density`.
/// Operates in place on `buf_a` (density_cmy). When `grain_blur > 0.4`,
/// follows up with a separable Gaussian blur that uses `buf_b` as mid
/// (free at this point — DIR's `density_curve_0` already overwrote
/// buf_b's role).
#[cfg(feature = "wgpu-backend")]
#[inline]
fn splitmix32_host(mut z: u32) -> u32 {
    z = (z ^ (z >> 16)).wrapping_mul(0x85ebca6b);
    z = (z ^ (z >> 13)).wrapping_mul(0xc2b2ae35);
    z ^ (z >> 16)
}

#[cfg(feature = "wgpu-backend")]
struct GrainState {
    vertical: Option<spectral_tables::VerticalGrain>,
    microstructure: Option<GlareState>,
    grain_dispatch: DispatchJob,
    grain_groups: [u32; 2],
    blur: Option<BlurJob>,
    blur_pipe_h: CachedPipelineRef,
    blur_pipe_v: CachedPipelineRef,
    /// Keeps the sublayer curve storage buffers (axis, layers) alive for the
    /// exact CPU sublayer model; `None` for the simple per-channel model.
    _sublayer_bufs: Option<[AuditBuffer; 2]>,
}

#[cfg(feature = "wgpu-backend")]
fn grain_layers_source(uniform_mono: bool) -> &'static str {
    const SHADER: &str = include_str!("../../spektrafilm-shaders/wgsl/grain_layers.wgsl");
    static MONO: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    if !uniform_mono { return SHADER; }
    // Only the size of workgroup memory changes. All interpolations and
    // RNG streams share the same source, including non-neutral pixels.
    MONO.get_or_init(|| SHADER.replace(
        "const CACHE_CHANNELS: u32 = 3u;", "const CACHE_CHANNELS: u32 = 1u;"))
}

#[cfg(feature = "wgpu-backend")]
fn build_grain_state(
    device: &wgpu::Device,
    gp: &crate::GrainGpuParams,
    region: [u32; 4],
    buf_a: &AuditBuffer,
    buf_b: &AuditBuffer,
    from_b: bool,
    vertical_rect: Option<[u32; 4]>,
    tables: Option<&crate::PreparedGpuTables>,
    backend: &WgpuBackend,
) -> GrainState {
    let [ox, oy, width, height] = region;
    // Global coordinates keep both grain models stable across tile boundaries.
    // The caller validated even the last pixel of the original tile fits u32.
    let pixel_offset = gp.pixel_offset + oy * gp.full_width + ox;
    let n_pixels = (width as usize) * (height as usize);
    let limit = device.limits().max_compute_workgroups_per_dimension;
    let linear = width.div_ceil(16).max(height.div_ceil(16)) > limit;
    let grain_groups = if linear { [(n_pixels as u32).div_ceil(256), 1] }
        else { [width.div_ceil(16), height.div_ceil(16)] };

    // Grain pass: exact CPU sublayer model when `gp.sublayers` is set,
    // otherwise the simple per-channel model. Both leave density in buf_a.
    let (grain_dispatch, sublayer_bufs) = if let Some(sl) = gp.sublayers.as_ref() {
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct GrainLayersParams {
            n_pixels: u32,
            base_seed: u32,
            monochrome: u32,
            n_points: u32,
            sign: f32,
            fast_sampling: u32,
            _pad1: f32,
            _pad2: f32,
            density_min: [f32; 4],
            grain_uniformity: [f32; 4],
            // Matches the WGSL `Params.pixel_offset` tail field (struct is
            // 16-byte-rounded, so 3 pad words follow).
            pixel_offset: u32,
            tile_width: u32,
            full_width: u32,
            _pad3: u32,
            sl_params: [[f32; 4]; 9],
            seeds: [[u32; 4]; 3],
        }
        let uniform_mono = gp.monochrome
            && gp.density_min[0] == gp.density_min[1]
            && gp.density_min[1] == gp.density_min[2]
            && gp.grain_uniformity[0] == gp.grain_uniformity[1]
            && gp.grain_uniformity[1] == gp.grain_uniformity[2]
            && sl.sl_params[0..3] == sl.sl_params[3..6]
            && sl.sl_params[3..6] == sl.sl_params[6..9]
            && crate::PreparedGpuTables::grain_mono(tables, sl);
        let grain_pipe = backend.cached_pipeline(
            grain_layers_source(uniform_mono),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
                wgpu::BufferBindingType::Storage { read_only: true },
            ],
        );
        let mut seeds = [[0u32; 4]; 3];
        for ch in 0..3u32 {
            let seed_ch = if gp.monochrome { 0u32 } else { ch };
            for sub in 0..3u32 {
                seeds[ch as usize][sub as usize] =
                    splitmix32_host(seed_ch.wrapping_add(sub * 10).wrapping_add(gp.base_seed));
            }
        }
        let params = GrainLayersParams {
            n_pixels: n_pixels as u32,
            base_seed: gp.base_seed,
            monochrome: if uniform_mono { 2 } else { u32::from(gp.monochrome) },
            n_points: sl.n_points,
            sign: sl.sign,
            fast_sampling: u32::from(gp.fast_sublayer_sampling),
            _pad1: 0.0,
            _pad2: 0.0,
            density_min: [gp.density_min[0], gp.density_min[1], gp.density_min[2], 0.0],
            grain_uniformity: [
                gp.grain_uniformity[0],
                gp.grain_uniformity[1],
                gp.grain_uniformity[2],
                0.0,
            ],
            pixel_offset,
            tile_width: width,
            full_width: gp.full_width,
            _pad3: u32::from(linear) | (u32::from(from_b) << 1),
            sl_params: sl.sl_params,
            seeds,
        };
        let params_buf = device.tile_uniform(&backend.queue, "grain_layers_params", bytemuck::bytes_of(&params));
        let axis_bytes = bytemuck::cast_slice(&sl.axis);
        let axis_buf = backend.tables.upload_profile(tables, "grain_layers_axis", axis_bytes, || {
            device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("grain_layers_axis"),
                contents: axis_bytes,
                usage: wgpu::BufferUsages::STORAGE,
            })
        });
        let layers_bytes = bytemuck::cast_slice(&sl.layers);
        let layers_buf = backend.tables.upload_profile(tables, "grain_layers_layers", layers_bytes, || {
            device.census_create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("grain_layers_layers"),
                contents: layers_bytes,
                usage: wgpu::BufferUsages::STORAGE,
            })
        });
        let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("grain_layers_bg"),
            layout: &grain_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: axis_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: layers_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: buf_a.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 4,
                    resource: buf_b.as_entire_binding(),
                },
            ],
        });
        (
            DispatchJob {
                _params_buf: params_buf,
                pipeline: grain_pipe,
                bg,
            },
            Some([axis_buf, layers_buf]),
        )
    } else {
        let grain_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/grain.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: false },
                wgpu::BufferBindingType::Storage { read_only: true },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct GrainParams {
            n_pixels: u32,
            base_seed: u32,
            n_sub_layers: u32,
            monochrome: u32,
            density_min: [f32; 4],
            density_max: [f32; 4],
            n_particles_per_pixel: [f32; 4],
            grain_uniformity: [f32; 4],
            // Matches the WGSL `Params.pixel_offset` tail field (struct is
            // 16-byte-rounded, so 3 pad words follow).
            pixel_offset: u32,
            tile_width: u32,
            full_width: u32,
            _pad: u32,
        }
        let params = GrainParams {
            n_pixels: n_pixels as u32,
            base_seed: gp.base_seed,
            n_sub_layers: gp.n_sub_layers.max(1),
            monochrome: gp.monochrome as u32,
            density_min: [gp.density_min[0], gp.density_min[1], gp.density_min[2], 0.0],
            density_max: [gp.density_max[0], gp.density_max[1], gp.density_max[2], 0.0],
            n_particles_per_pixel: [
                gp.n_particles_per_pixel[0],
                gp.n_particles_per_pixel[1],
                gp.n_particles_per_pixel[2],
                0.0,
            ],
            grain_uniformity: [
                gp.grain_uniformity[0],
                gp.grain_uniformity[1],
                gp.grain_uniformity[2],
                0.0,
            ],
            pixel_offset,
            tile_width: width,
            full_width: gp.full_width,
            _pad: u32::from(linear) | (u32::from(from_b) << 1),
        };
        let params_buf = device.tile_uniform(&backend.queue, "grain_params", bytemuck::bytes_of(&params));
        let bg = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("grain_bg"),
            layout: &grain_pipe.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: buf_a.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 2,
                    resource: buf_b.as_entire_binding(),
                },
            ],
        });
        (
            DispatchJob {
                _params_buf: params_buf,
                pipeline: grain_pipe,
                bg,
            },
            None,
        )
    };

    // Optional post-blur: blur buf_a → buf_a in place (H writes mid=buf_b,
    // V reads buf_b writes buf_a, separate compute passes so no aliasing).
    let blur_layout = &[
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    let fast_fir = !cfg!(feature = "resource-audit");
    let blur_pipe_h = backend.cached_pipeline(
        if fast_fir { ORIGINAL_FIR_H }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_h.wgsl") },
        blur_layout,
    );
    let blur_pipe_v = backend.cached_pipeline(
        if fast_fir { ORIGINAL_FIR_V }
        else { include_str!("../../spektrafilm-shaders/wgsl/gaussian_blur_v.wgsl") },
        blur_layout,
    );
    let mut vertical = None;
    let blur = if gp.grain_blur > 0.0 {
        let sigma = gp.grain_blur.max(0.01);
        let radius = fir_blur_radius(sigma);
        let kernel_f32 = physical_fir_kernel(sigma, radius);
        if let Some(rect) = vertical_rect {
            let mut weights = [0.; 16];
            weights[..kernel_f32.len()].copy_from_slice(&kernel_f32);
            vertical = Some(spectral_tables::VerticalGrain {
                size: [width, height], radius, pad: 0, rect, weights,
            });
        }

        let kernel_buf = device.tile_constant(&wgpu::util::BufferInitDescriptor {
            label: Some("grain_blur_kernel"),
            contents: bytemuck::cast_slice(&kernel_f32),
            usage: wgpu::BufferUsages::STORAGE,
        });
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct BlurParams {
            width: u32,
            height: u32,
            radius: u32,
            _pad: u32,
        }
        let params = BlurParams {
            width,
            height,
            radius,
            _pad: 0,
        };
        let params_buf = device.tile_uniform(&backend.queue, "grain_blur_params",
            bytemuck::bytes_of(&params));
        let bg_h = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("grain_blur_h_bg"),
            layout: &blur_pipe_h.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: buf_a.as_entire_binding(),
                }, // src
                AuditBindGroupEntry {
                    binding: 2,
                    resource: kernel_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: buf_b.as_entire_binding(),
                }, // mid
            ],
        });
        let bg_v = device.audit_create_bind_group(&AuditBindGroupDescriptor {
            label: Some("grain_blur_v_bg"),
            layout: &blur_pipe_v.layout,
            entries: &[
                AuditBindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 1,
                    resource: buf_b.as_entire_binding(),
                }, // mid
                AuditBindGroupEntry {
                    binding: 2,
                    resource: kernel_buf.as_entire_binding(),
                },
                AuditBindGroupEntry {
                    binding: 3,
                    resource: buf_a.as_entire_binding(),
                }, // dst (in place)
            ],
        });
        Some(BlurJob {
            resampling: None,
            _kernel_buf: kernel_buf,
            _params_buf: params_buf,
            bg_h,
            bg_v,
        })
    } else {
        None
    };

    let microstructure = gp.microstructure.map(|[sigma, spread]| {
        let sigma_log = (1.0 + sigma * sigma).ln().sqrt();
        let noise = crate::GlareGpuParams {
            mu: -0.5 * sigma_log * sigma_log, sigma: sigma_log,
            blur_px: if spread > 0.4 { spread } else { 0.0 },
            base_seed: gp.base_seed.wrapping_add(0x51f15e),
            rgb_offset: gp.density_min, pixel_offset, full_width: gp.full_width,
        };
        // Density is buf_a; buf_b is free scratch at this stage.
        build_noise_state(device, &noise, width, height, buf_b, buf_a, backend, true, gp.monochrome)
    });
    GrainState {
        vertical,
        microstructure,
        grain_dispatch,
        grain_groups,
        blur,
        blur_pipe_h,
        blur_pipe_v,
        _sublayer_bufs: sublayer_bufs,
    }
}

#[cfg(feature = "wgpu-backend")]
impl GrainState {
    fn restore_vertical(&self, encoder: &mut AuditCommandEncoder, a: &AuditBuffer, b: &AuditBuffer) {
        // A rejected LUT must feed the original, full spectral pipeline
        // precisely the same post-blur density and buffer roles.
        let Some(vertical) = self.vertical.as_ref() else { return; };
        let [w, h] = vertical.size;
        let blur = self.blur.as_ref().expect("vertical FIR requires a blur");
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("grain_vertical_fallback"), timestamp_writes: None,
            });
            pass.set_pipeline(&self.blur_pipe_v.pipeline);
            pass.set_bind_group(0, &blur.bg_v, &[]);
            pass.dispatch_workgroups(self.blur_pipe_v.blur_cols(w.div_ceil(16)), h.div_ceil(16), 1);
        }
        encoder.copy_buffer_to_buffer(b, 0, a, 0, u64::from(w) * u64::from(h) * 12);
    }

    fn encode_passes(
        &self,
        encoder: &mut AuditCommandEncoder,
        n_pixels: u32,
        workgroup_size: u32,
        wg_xy: (u32, u32),
    ) {
        // wgpu tracks compute resource transitions per dispatch. A plain
        // grain run and both separable blur axes can share one pass, even
        // though A and B swap read/write roles. Microstructure is a separate
        // chain and must still finish before the blur.
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("grain_compute"), timestamp_writes: None,
        });
        pass.set_pipeline(&self.grain_dispatch.pipeline.pipeline);
        pass.set_bind_group(0, &self.grain_dispatch.bg, &[]);
        pass.dispatch_workgroups(self.grain_groups[0], self.grain_groups[1], 1);
        if let Some(ms) = &self.microstructure {
            drop(pass);
            ms.encode_passes(encoder, n_pixels, workgroup_size, wg_xy);
            if self.blur.is_none() { return; }
            pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("grain_blur"), timestamp_writes: None,
            });
        }
        if let Some(b) = &self.blur {
            pass.set_pipeline(&self.blur_pipe_h.pipeline);
            pass.set_bind_group(0, &b.bg_h, &[]);
            pass.dispatch_workgroups(self.blur_pipe_h.blur_cols(wg_xy.0), wg_xy.1, 1);
            if self.vertical.is_some() { return; }
            pass.set_pipeline(&self.blur_pipe_v.pipeline);
            pass.set_bind_group(0, &b.bg_v, &[]);
            pass.dispatch_workgroups(self.blur_pipe_v.blur_cols(wg_xy.0), wg_xy.1, 1);
        }
    }
}

/// Detects whether a 1D sequence is uniformly spaced (within tight tolerance).
#[cfg(feature = "wgpu-backend")]
fn is_uniform(xs: &[f64]) -> bool {
    if xs.len() < 3 {
        return true;
    }
    let step = (xs[xs.len() - 1] - xs[0]) / (xs.len() as f64 - 1.0);
    let tol = step.abs() * 1e-9 + 1e-12;
    for i in 1..xs.len() {
        let expected = xs[0] + (i as f64) * step;
        if (xs[i] - expected).abs() > tol {
            return false;
        }
    }
    true
}


#[cfg(all(test, feature = "wgpu-backend"))]
mod resident_dispatch_tests {
    #[test]
    fn cinestill_final_add_clamps_only_the_completed_halo() {
        let Some(gpu)=super::WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"),"Required GPU unavailable");
            return;
        };
        let mut params=Vec::new();
        for v in [2u32,0,0,0] { params.extend_from_slice(&v.to_le_bytes()); }
        for v in [0.3f32,0.03,0.003,0.] { params.extend_from_slice(&v.to_le_bytes()); }
        let halo=[-0.000004f32,2.,-1.,0.,-2.,3.];
        let source=[0.2f32,0.3,0.4,-0.1,0.5,0.6];
        let result=gpu.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/halation_final_add.wgsl"),
            &[super::GpuBuffer::uniform(&params),
              super::GpuBuffer::storage_ro(bytemuck::cast_slice(&halo)),
              super::GpuBuffer::storage_rw(bytemuck::cast_slice(&source))],2,2);
        for i in 0..6 {
            let added=result[i]-source[i];
            assert!(added>=0.,"negative physical halo energy at {i}: {added}");
            let expected=source[i]+halo[i].max(0.)*[0.3f32,0.03,0.003][i%3];
            assert!((result[i]-expected).abs()<1e-7);
        }
        assert_eq!(result[3],source[3],"must not clamp the original exposure");
    }
    use super::*;

    fn glare_fence_fixture(data:&[f32],w:u32,h:u32)->crate::FilmChainParams<'_> {
        const AXIS:[f64;4]=[-4.,-2.,0.,2.];
        const CURVES:[[f64;3];4]=[[0.,0.,0.],[0.4,0.5,0.6],[1.,1.1,1.2],[2.,2.1,2.2]];
        const SPECTRAL:[[f64;3];81]=[[0.2,0.3,0.4];81];
        const BASE:[f64;81]=[0.;81];const LIGHT:[f64;81]=[1.;81];
        const MATRIX:[[f64;3];3]=[[1.,0.,0.],[0.,1.,0.],[0.,0.,1.]];
        crate::FilmChainParams {
            prepared_tables: None,
            print_grid:None,scan_grid:None,
            neutral_media:None,
            start_at:crate::ChainStart::Rgb,multiscale_origin: None,
            stage_batched:true,image:crate::ChainImage::F32(data,w,h),
            front:crate::FrontPass::Mallett2019{matrix:MATRIX},
            film_log_exposure:&AXIS,film_density_curves_normalized:&CURVES,film_gamma:1.,
            film_channel_density:&SPECTRAL,film_base_density:&BASE,print_illuminant:&LIGHT,
            print_sensitivity:&SPECTRAL,print_normalization_factor:0.05,print_log_exposure:&AXIS,
            print_density_curves:&CURVES,print_gamma:1.,print_channel_density:&SPECTRAL,
            print_base_density:&BASE,preflash:[0.01;3],viewing_illuminant:&LIGHT,
            scan_normalization:10.,scan_xyz_to_rgb:&MATRIX,bw_xyz_remap:None,scan_film:false,
            halation:Some(crate::HalationGpuParams{export_optics:false,back_reflection:None,scatter_amount:0.25,scatter_core_px:0.6,
                scatter_tail_px:1.2,scatter_tail_weight:[0.2,0.3,0.4],halation_amount:0.3,
                halation_strength_avg:0.1,halation_a_tot:[0.03;3],halation_first_sigma_px:0.7,
                halation_n_bounces:3,halation_bounce_decay:0.5,halation_renormalize:true}),
            dir_couplers:Some(crate::DirCouplersGpuParams{couplers_matrix_scaled:[[0.01;3];3],
                density_max:[2.2;3],is_positive:false,diffusion_size_px:0.8,diffusion_tail_px:1.3,
                diffusion_tail_weight:0.2,density_curves_0:&CURVES,log_exposure:&AXIS,gamma_factor:1.}),
            grain:Some(crate::GrainGpuParams{fast_sublayer_sampling:false,density_min:[0.;3],density_max:[2.2;3],
                n_particles_per_pixel:[128.;3],grain_uniformity:[0.8;3],n_sub_layers:1,
                base_seed:42,grain_blur:0.65,microstructure:None,monochrome:false,
                pixel_offset:0,full_width:w,sublayers:None}),
            glare:None,gamut:None,unsharp:None,camera_lens_blur_px:Some(0.6),scanner_lens_blur_px:None,
            highlight_boost:None,diffusion:None,enlarger_diffusion:None,diffusion_scattered:None,
            enlarger_scattered:None,stop_after:crate::ChainStop::Full,print_exposure_scale:1.,
            output_cctf_encoding:false,defer_gamut_to_cpu:true,
        }
    }

    #[cfg(not(feature="resource-audit"))]
    #[test]
    fn optical_work_admits_production_extents_and_rejects_unbounded_profiles() {
        let p = glare_fence_fixture(&[0.;3],1,1);
        let mut hp = p.halation.unwrap();
        for (edge, extent) in [(1536, [1152,862]), (2048, [892,931])] {
            hp.scatter_core_px = 2.2 * edge as f32 / 35000.;
            hp.scatter_tail_px = 9.7 * edge as f32 / 35000.;
            hp.halation_first_sigma_px = 65. * edge as f32 / 35000.;
            assert!(hp.halation_first_sigma_px > 2.);
            assert!(optical_join_work(extent, &hp, false, false).unwrap() <= 96 << 20);
        }
        hp.scatter_core_px = 3.75;
        hp.scatter_tail_px = 16.55;
        hp.halation_first_sigma_px = 111.;
        assert!(optical_join_work([1257,1273], &hp, true, false).unwrap() <= 128 << 20);
        assert!(optical_join_work([1257,1273], &hp, false, false).unwrap() > 128 << 20);
        assert!(optical_join_work([2048,2048], &hp, true, false).is_none());
        hp.scatter_core_px = f32::NAN;
        assert!(optical_join_work([1257,1273], &hp, true, false).is_none());
    }

    #[cfg(not(feature="resource-audit"))]
    #[test]
    fn hanatos_field_mix_matches_standalone_passes_at_off_grid_edges() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (w,h) = (79u32,57u32);
        let input: Vec<f32> = (0..w*h*3).map(|i| (i % 137) as f32 / 120.0 - 0.5).collect();
        let mut field: Vec<f32> = (0..32*31*3).map(|i| (i % 159) as f32 / 178.0).collect();
        let _phases = gpu.export_phase_scope();
        let _scope = gpu.export_tile_scope(u64::from(w*h));
        let rect = [1,2,w-3,h-5];
        for mono in [false, true, false] {
            let table = spektrafilm_math::spectral::TcLut {
                size: 7, channels: 3, data: (0..7*7*3).map(|i| {
                    ((if mono {i/3} else {i}) % 43) as f64 / 38.
                }).collect(),
            };
            let prepared = crate::PreparedGpuTables::new(Some(&table), None);
            for shift in [1, 7, 13] {
                field[211] = shift as f32 * 0.07;
                let mut p = glare_fence_fixture(&input, w, h);
                p.camera_lens_blur_px = None;
                p.multiscale_origin = Some([shift,shift]);
                p.prepared_tables = Some(&prepared);
                p.front = crate::FrontPass::Hanatos2025 {
                    tc_lut: prepared.tc_lut().unwrap(),
                    rgb_to_adapted_xyz: [[0.9,0.05,0.08],[0.7,0.77,0.3],[0.02,0.2,1.1]],
                };
                p.stop_after = crate::ChainStop::FilmLog;
                p.halation.as_mut().unwrap().export_optics = true;
                p.diffusion_scattered = Some(crate::DiffusionScatteredGpu {
                    field: &field, crop: [0,0,32,31], small_w:32, small_h:31,
                    band_x0:shift, band_y0:shift, d:4, p_s:0.25,
                });
                let reference = gpu.try_run_export_tile_controlled(&p, rect, None, &mut ||true).unwrap();
                let upload = gpu.preupload_export_rows(&input,w as usize*3,w as usize,h as usize,0).unwrap();
                p.image = crate::ChainImage::Uploaded(&upload,w,h);
                let actual = gpu.try_export_pending(&p,rect,&upload,&mut ||true).unwrap().finish().unwrap();
                assert_eq!(actual.data.len(),reference.data.len());
                assert!(actual.data.iter().zip(reference.data).all(|(a,b)| a.to_bits() == (b as f32).to_bits()));
            }
        }
    }

    #[test]
    fn mono_grain_layers_use_one_cache_channel_and_validate() {
        let source = super::grain_layers_source(true);
        assert!(source.contains("const CACHE_CHANNELS: u32 = 1u;"));
        let module = wgpu::naga::front::wgsl::parse_str(source)
            .unwrap_or_else(|e| panic!("{}",e.emit_to_string(source)));
        wgpu::naga::valid::Validator::new(wgpu::naga::valid::ValidationFlags::all(),
            wgpu::naga::valid::Capabilities::all()).validate(&module).unwrap();
    }

    #[cfg(not(feature="resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_camera_prefix_joins_at_tri_x_8mm_export_pitch() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (w,h) = (1257,1273);
        let data: Vec<f32> = (0..(w*h*3)).map(|i| (i%173) as f32 / 170.).collect();
        let mut p = glare_fence_fixture(&data, w, h);
        p.camera_lens_blur_px = None;
        p.multiscale_origin = Some([0,0]);
        p.stop_after = crate::ChainStop::FilmLog;
        let hp = p.halation.as_mut().unwrap();
        hp.scatter_core_px = 3.75;
        hp.scatter_tail_px = 16.55;
        hp.halation_first_sigma_px = 111.;
        hp.export_optics = true;
        let (sw,sh) = (w.div_ceil(8),h.div_ceil(8));
        let field = vec![0.3; (sw*sh*3) as usize];
        p.diffusion_scattered = Some(crate::DiffusionScatteredGpu {
            field: &field, crop: [0,0,sw,sh], small_w:sw, small_h:sh,
            band_x0:0, band_y0:0, d:8, p_s:0.25,
        });
        let rect = [300,300,650,650];
        let input = gpu.preupload_export_rows(&data,w as usize*3,w as usize,h as usize,0).unwrap();
        let _scope = gpu.export_tile_scope(u64::from(w*h));
        p.image = crate::ChainImage::Uploaded(&input,w,h);
        let before = gpu.thread_submits();
        let actual = gpu.try_export_pending(&p,rect,&input,&mut ||true).unwrap().finish().unwrap();
        assert_eq!(gpu.thread_submits()-before, 1, "complete bounded Tri-X prefix");
        p.image = crate::ChainImage::F32(&data,w,h);
        let before = gpu.thread_submits();
        let reference = gpu.try_run_export_tile_controlled(&p, rect, None, &mut ||true).unwrap();
        assert!(gpu.thread_submits() - before >= 2, "reference must retain the split prefix");
        assert_eq!(actual.data.len(),reference.data.len());
        assert!(actual.data.iter().zip(reference.data).all(|(a,b)| a.to_bits() == (b as f32).to_bits()));
    }

    #[cfg(not(feature="resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_sized_35mm_preview_submits_once_at_both_production_pitches() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        for (fw,fh,w,h) in [(1152,1536,1152,862), (1536,2048,892,931)] {
            let data: Vec<f32> = (0..(fw*fh*3)).map(|i| (i%173) as f32 / 170.).collect();
            let source = crate::PreviewSource::new(&data,fw,fh).unwrap();
            let mut dst = vec![0.; data.len()];
            let mut tile = source.tile([0,0,w,h],[0,0,w,h],&mut dst).unwrap();
            let mut p = glare_fence_fixture(&data,w,h);
            p.camera_lens_blur_px = None;
            p.multiscale_origin = Some([0,0]);
            p.image = crate::ChainImage::Preview(tile.input());
            p.defer_gamut_to_cpu = false;
            p.grain.as_mut().unwrap().full_width = fw;
            p.print_grid = Some(crate::SpectralGrid { size: 17, low: [0.;3], high: [2.;3] });
            p.scan_grid = p.print_grid;
            let hp = p.halation.as_mut().unwrap();
            hp.scatter_core_px = 2.2 * fh as f32 / 35000.;
            hp.scatter_tail_px = 9.7 * fh as f32 / 35000.;
            hp.halation_first_sigma_px = 65. * fh as f32 / 35000.;
            hp.halation_n_bounces = 3;
            let dir = p.dir_couplers.as_mut().unwrap();
            dir.diffusion_size_px = 20. * fh as f32 / 35000.;
            dir.diffusion_tail_px = 200. * fh as f32 / 35000.;
            assert_eq!(crate::optical_blur_factor(dir.diffusion_tail_px * TAIL_FIT[2].1), 4);
            let _scope = gpu.preview_tile_scope_sized(1,0,None,(w*h) as usize);
            let before = gpu.thread_submits();
            gpu.try_preview_into(&p,&mut tile,&mut ||true).unwrap();
            if gpu.mappable_primary_buffers() {
                assert_eq!(gpu.thread_submits() - before, 1, "{} x {}",fw,fh);
            }
        }
    }

    #[cfg(not(feature="resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_double_readback_isolated_recycled_and_drained_on_cancellation() {
        use crate::{ChainImage, ChainStart, FilmDensityCapture, FilmDensitySample};
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (w,h) = (93u32,59u32);
        let rect = [19,13,52,31];
        let stride = w as usize * 3 + 3;
        let frames: Vec<_> = (0..3).map(|k| (0..stride*h as usize).map(|i|
            ((i + k * 17)%173) as f32 / 170. - 0.5).collect::<Vec<_>>()).collect();
        let request = || FilmDensityCapture {
            samples: vec![ FilmDensitySample {x:21,y:14,index:3}, FilmDensitySample {x:70,y:43,index:5} ], result:None,
        };
        let configure = |p: &mut crate::FilmChainParams<'_>| {
            p.start_at = ChainStart::FilmLog;
            p.camera_lens_blur_px = None;
            p.multiscale_origin = Some([0,0]);
            p.print_grid = Some(crate::SpectralGrid { size: 17, low: [0.;3], high: [2.;3] });
            p.scan_grid = p.print_grid;
        };
        let reference: Vec<_> = frames.iter().map(|frame| {
            let input = crate::ExportInput::from(frame.chunks(stride)
                .flat_map(|row| row[..w as usize*3].iter().copied()).collect::<Vec<_>>());
            let mut p = glare_fence_fixture(&input,w,h);
            configure(&mut p);
            let mut tap = request();
            let rgb = gpu.try_export_rgb(&p,rect,&input,Some(&mut tap),&mut ||true).unwrap();
            (rgb.data,tap.result.unwrap())
        }).collect();
        assert_ne!(reference[0].1,reference[1].1);
        let _scope = gpu.export_tile_scope(u64::from(w*h));
        let prepare = |i: usize| {
            gpu.preupload_export_rows(&frames[i%3], stride,w as usize,h as usize,0).unwrap()
        };
        let submit = |input: crate::ExportInput| {
            assert_eq!(input.len(), (w*h*3) as usize);
            assert!(input.all_finite());
            let mut p = glare_fence_fixture(&[],w,h);
            configure(&mut p);
            p.image = ChainImage::Uploaded(&input, w,h);
            let ticket = gpu.try_export_pending_capture(&p,rect,&input,&request(),&mut ||true).unwrap();
            assert!(gpu.thread_resident_failure().is_none(), "success must be clean before the next call resets the trace");
            if input.cpu_data().is_none() {
                assert!(gpu.try_export_pending(&p,rect,&input,&mut ||true).is_none());
            }
            ticket
        };
        let before = gpu.thread_binding_counts();
        // Prefetch before submission, when the current primary is still
        // owned by the encoder and only its predecessor can be in the pool.
        let first = prepare(0);
        let mut prefetched = prepare(1);
        THREAD_RESIDENT_FAILURE.with(|v| v.set(None));
        let mut previous = submit(first);
        assert!(gpu.thread_resident_failure().is_none(), "a pending map is not a failed submission");
        for i in 0..34 {
            let input = std::mem::replace(&mut prefetched, prepare(i+2));
            let current = submit(input);
            let mut tap = request();
            let rgb = previous.finish_capture(&mut tap).unwrap();
            assert_eq!((rgb.width,rgb.height), (rect[2],rect[3]));
            assert_eq!(tap.result.unwrap(),reference[i%3].1);
            assert!(rgb.data.iter().zip(&reference[i%3].0).all(|(a,b)| a.to_bits()==b.to_bits()));
            gpu.recycle_export_rgb(rgb.data);
            previous = current;
        }
        drop(previous);
        drop(prefetched);
        assert!(gpu.thread_resident_failure().is_none(), "a drained cancel must not publish a failure");
        assert_eq!(gpu.preupload_pool.lock().unwrap().created, 2);
        let [all, bypass, hit] = gpu.thread_binding_counts();
        let (all, bypass, hit) = (all-before[0], bypass-before[1], hit-before[2]);
        eprintln!("export descriptor attempts={all} unkeyable={bypass} hits={hit}");
        assert!(hit*100 >= all*80 && all>100);
        assert!(gpu.is_healthy() && !gpu.completion_uncertain());
        gpu.clear_preupload_pool();
        let mut invalid = frames[0].clone();
        invalid[stride * (h as usize-1) + w as usize*3 - 1] = f32::NAN;
        assert!(!gpu.preupload_export_rows(&invalid,stride,w as usize,h as usize,0).unwrap().all_finite());
        assert!(gpu.preupload_export_rows(&invalid,stride,w as usize+2,h as usize,0).is_none());
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn real_gpu_prepared_front_scalar_maximum_and_boosted_boxes_match_resident_f64() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        for [w, h] in [[1, 1], [31, 22], [73, 53], [2051, 1]] {
            let mut src: Vec<_> = (0..w*h*3).map(|i| (i%37) as f32 / 31. - 0.006).collect();
            *src.last_mut().unwrap() = 1.85;
            let mut p = glare_fence_fixture(&src, w, h);
            p.stop_after = crate::ChainStop::Front;
            let raw = gpu.try_run_film_chain_controlled(&p, &mut || true).unwrap();
            let maximum = raw.data.iter().fold(0f32, |a, &b| a.max(b as f32));
            let mut pass = gpu.prepare_front_maximum(&p.front).unwrap();
            let before = gpu.thread_submits();
            assert!(pass.run(&src, [w, h], &mut || false).is_none());
            assert!(pass.run(&src[1..], [w, h], &mut || true).is_none());
            let result = pass.run(&src, [w, h], &mut || true).unwrap();
            assert_eq!(gpu.thread_submits(), before + 1);
            assert_eq!([result.width, result.height], [1, 1]);
            assert!(result.data.iter().all(|&v| (v as f32).to_bits() == maximum.to_bits()));
            for headroom_ev in [0., 0.42] {
                let hp = crate::HighlightBoostGpuParams {
                    max_raw_override: Some(maximum), headroom_ev, headroom_from_ev: -3.,
                    headroom_to_ev: -0.1, boost_ev: 0.7, boost_range: 2., protect_ev: 0.4,
                };
                p.highlight_boost = Some(hp);
                let reference = gpu.try_run_film_chain_controlled(&p, &mut || true).unwrap();
                for d in [2, 3, 11, 32] {
                    let mut fast = gpu.prepare_front_boosted_boxes(&p.front, d, hp).unwrap();
                    assert!(fast.run(&src, [w, h], &mut || false).is_none());
                    let input = gpu.preupload_export(src.clone());
                    let out = fast.run_checked(&input, [w, h], &mut || true).unwrap();
                    assert_eq!([out.width, out.height], [w.div_ceil(d), h.div_ceil(d)]);
                    for sy in 0..out.height {
                        for sx in 0..out.width {
                            let mut sum = [0f64; 3];
                            let mut count = 0;
                            for y in sy*d..((sy+1)*d).min(h) {
                                for x in sx*d..((sx+1)*d).min(w) {
                                    for c in 0..3 { sum[c] += reference.data[((y*w+x)*3) as usize+c] as f64; }
                                    count += 1;
                                }
                            }
                            for c in 0..3 {
                                let a = out.data[((sy*out.width+sx)*3) as usize+c];
                                let b = spektrafilm_math::precision::from_f64(sum[c] / f64::from(count));
                                assert_eq!(a.to_bits(), b.to_bits(), "{sx},{sy} d={d} c={c}");
                            }
                        }
                    }
                }
            }
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn real_gpu_preview_box_scatter_and_post_halation_match_full_spatial_endpoints() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        for [w, h] in [[13, 9], [18, 19], [23, 27], [68, 44], [513, 389]] {
            let src: Vec<_> = (0..w*h*3).map(|i| (i%73) as f32 / 41. + 0.01).collect();
            let mut p = glare_fence_fixture(&src, w, h);
            p.camera_lens_blur_px = None;
            p.stop_after = crate::ChainStop::ScatteredRaw;
            p.dir_couplers = None;
            p.grain = None;
            let reference = gpu.try_run_film_chain_controlled(&p, &mut || true).unwrap();
            let core = [4, 4, w-4, h-4];
            let rect = [0, 0, w, h];
            let (rw, rh) = ((w-4).div_ceil(4), (h-4).div_ceil(4));
            let mut boxes = vec![0.; (rw*rh*3) as usize];
            let mut out = crate::PreviewOutput::for_scatter_boxes(&src, [w,h], rect, core, &mut boxes).unwrap();
            p.image = crate::ChainImage::Preview(out.input());
            let before = gpu.thread_submits();
            assert!(gpu.try_preview_spatial_into(&p, &mut out, &mut || false).is_none());
            assert_eq!(gpu.thread_submits(), before);
            gpu.try_preview_spatial_into(&p, &mut out, &mut || true).unwrap();
            assert_eq!(gpu.thread_submits(), before + 1);
            for sy in 0..rh {
                for sx in 0..rw {
                    let mut sum = [0f32;3];
                    let mut count = 0;
                    for y in 4+sy*4..(8+sy*4).min(h) {
                        for x in 4+sx*4..(8+sx*4).min(w) {
                            for c in 0..3 { sum[c] += reference.data[((y*w+x)*3) as usize+c] as f32; }
                            count += 1;
                        }
                    }
                    for c in 0..3 {
                        let a = boxes[((sy*rw+sx)*3) as usize+c];
                        let b = sum[c] * (1. / count as f32);
                        assert_eq!(a.to_bits(), b.to_bits(), "{sx},{sy} c={c} count={count}");
                    }
                }
            }
            for post in [false, true] {
                let mut p = glare_fence_fixture(&src, w, h);
                p.dir_couplers = None;
                p.grain = None;
                p.camera_lens_blur_px = None;
                p.stop_after = crate::ChainStop::ScatteredRaw;
                if post {
                    p.halation = None;
                    p.start_at = crate::ChainStart::PostHalationRaw;
                    p.stop_after = crate::ChainStop::FilmLog;
                }
                let expected = gpu.try_run_film_chain_controlled(&p, &mut || true).unwrap();
                let mut dst = vec![0.; src.len()];
                let mut out = crate::PreviewOutput::for_region(&src, [w,h], rect, rect, &mut dst).unwrap();
                p.image = crate::ChainImage::Preview(out.input());
                gpu.try_preview_spatial_into(&p, &mut out, &mut || true).unwrap();
                assert!(dst.iter().zip(expected.data).all(|(a,b)| a.to_bits() == (b as f32).to_bits()));
            }
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn prepared_front_matches_resident_and_does_not_submit_invalid_or_cancelled_strips() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let table = spektrafilm_math::spectral::TcLut {
            size: 7, channels: 3, data: (0..7*7*3).map(|i| (i%43) as f64/38.).collect()
        };
        let matrix = [[0.9,0.05,0.08],[0.7,0.77,0.3],[0.02,0.2,1.1]];
        for front in [crate::FrontPass::Mallett2019 { matrix },
                crate::FrontPass::Hanatos2025 {tc_lut: &table, rgb_to_adapted_xyz: matrix}] {
            for factor in [2, 5, 11, 32] {
                let mut fast = gpu.prepare_front_boxes(&front, factor).unwrap();
                for [w,h] in [[113,83],[17,7],[73,51],[1,1]] {
                    let src: Vec<_> = (0..w*h*3).map(|i| (i%73) as f32/41.-0.003).collect();
                    let mut p = glare_fence_fixture(&src,w,h);
                    p.stop_after = crate::ChainStop::Front;
                    p.front = front.clone();
                    let reference = gpu.try_front_boxes(&p, factor, &mut || true).unwrap();
                    let before = gpu.thread_submits();
                    let stages = gpu.thread_preview_counts();
                    let _ = gpu.take_preview_longest_ms();
                    assert!(fast.run(&src,[w,h],&mut || false).is_none());
                    assert!(fast.run(&src[1..],[w,h],&mut || true).is_none());
                    let mut invalid = src.clone();
                    invalid[0] = f32::NAN;
                    assert!(fast.run(&invalid,[w,h],&mut || true).is_none());
                    let bad = crate::ExportInput::from(invalid);
                    assert!(fast.run_checked(&bad,[w,h],&mut || true).is_none());
                    let input = gpu.preupload_export(src.clone());
                    if w == 113 && factor == 2 {
                        let _busy = gpu.acquire_dispatch();
                        let mut calls = 0;
                        let queued = fast.run_checked(&input,[w,h],&mut || {
                            calls += 1;
                            calls == 1
                        });
                        assert!(queued.is_none());
                        assert_eq!(calls,2);
                    }
                    assert!(fast.run_checked(&input,[w,h],&mut || false).is_none());
                    assert!(fast.run_checked(&input,[w+1,h],&mut || true).is_none());
                    assert_eq!(gpu.thread_submits(),before);
                    let result = fast.run(&src,[w,h],&mut || true).unwrap();
                    assert_eq!(gpu.thread_submits(),before+1);
                    assert_eq!(gpu.thread_preview_counts()[0],stages[0]+1);
                    assert!(gpu.take_preview_longest_ms()>0.);
                    assert_eq!(gpu.take_preview_longest_ms(),0.);
                    assert_eq!([result.width,result.height],[w.div_ceil(factor), h.div_ceil(factor)]);
                    assert_eq!(result.data.len(),reference.data.len());
                    // Reusing the CPU owner after consuming the upload must
                    // never read the reduced output as the next input.
                    for checked in [result,
                        fast.run_checked(&input,[w,h],&mut || true).unwrap(),
                        fast.run_checked(&input,[w,h],&mut || true).unwrap()] {
                        assert_eq!(checked.data.len(),reference.data.len());
                        for (a,b) in checked.data.iter().zip(&reference.data) {
                            assert_eq!(a.to_bits(),b.to_bits());
                        }
                    }
                    assert!(input.ready.take().is_none());
                    assert_eq!(gpu.thread_submits(),before+3);
                }
            }
            for d in [0,1,33] { assert!(gpu.prepare_front_boxes(&front,d).is_none()); }
        }
    }

    #[test]
    fn preview_front_dispatch_and_gaussian_support_cover_short_tails() {
        for n in [1, 255, 256, 257, 2049] {
            assert_eq!(highlight_dispatch_values(n, 0.42), n);
            assert_eq!(highlight_dispatch_values(n, 0.), n * 3);
        }
        for h in [1u32, 17, 53, 768] {
            for y in 0..h {
                for rows in [1, (h-y).min(17), h-y] {
                    for radius in [0, 1, 16, 152, 192, 256] {
                        let [gx, gh, gv] = gaussian_core_groups([1, y, 31, rows], h, radius);
                        assert_eq!(gx, 2);
                        assert_eq!(gv, rows.div_ceil(16));
                        let first = y.saturating_sub(radius);
                        assert!(first + gh*16 >= (y + gv*16 + radius).min(h));
                        assert!(gh <= h.div_ceil(16));
                    }
                }
            }
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn real_gpu_preview_print_linear_from_film_log_matches_rgb_without_second_front() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        use crate::{ChainStart, ChainStop, HighlightBoostGpuParams};
        let (w, h) = (43, 35);
        let src: Vec<f32> = (0..w*h*3).map(|i| 0.03 + (i%71) as f32 * 0.021).collect();
        let hp = HighlightBoostGpuParams {
            max_raw_override: Some(1.5), headroom_ev: 0.2, headroom_from_ev: -3.,
            headroom_to_ev: -0.1, boost_ev: 0.3, boost_range: 2., protect_ev: 0.4,
        };
        for batched in [false, true] {
            let mut rgb = glare_fence_fixture(&src, w, h);
            rgb.stage_batched = batched;
            rgb.highlight_boost = Some(hp);
            rgb.stop_after = ChainStop::PrintLinear;
            let reference = gpu.try_run_film_chain_controlled(&rgb, &mut || true).unwrap();
            rgb.stop_after = ChainStop::FilmLog;
            let log = gpu.try_run_film_chain_controlled(&rgb, &mut || true).unwrap();
            let samples: Vec<_> = log.data.iter().map(|&v| v as f32).collect();
            let mut p = glare_fence_fixture(&samples, w, h);
            p.start_at = ChainStart::FilmLog;
            p.stop_after = ChainStop::PrintLinear;
            p.stage_batched = batched;
            // Invalid as a new promotion, but already baked into these logs.
            p.highlight_boost = Some(HighlightBoostGpuParams { boost_ev: -1., ..hp });
            let before = gpu.thread_submits();
            assert!(gpu.try_run_film_chain_controlled(&p, &mut || false).is_none());
            p.scan_film = true;
            assert!(gpu.try_run_film_chain_controlled(&p, &mut || true).is_none());
            assert_eq!(gpu.thread_submits(), before);
            p.scan_film = false;
            let printed = gpu.try_run_film_chain_controlled(&p, &mut || true).unwrap();
            assert_eq!([printed.width, printed.height], [w, h]);
            assert!(printed.data.iter().zip(&reference.data).all(|(a,b)| a.to_bits() == b.to_bits()));
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn real_gpu_preview_front_global_max_equals_local_reduction_at_rgb_tails() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let _scope = gpu.preview_constants_scope();
        for n in [1u32, 255, 256, 257, 2049] {
            let mut src: Vec<f32> = (0..n*3).map(|i| (i%61) as f32 * 0.02).collect();
            *src.last_mut().unwrap() = 2.1;
            let mut p = glare_fence_fixture(&src, n, 1);
            p.stop_after = crate::ChainStop::Front;
            let raw = gpu.try_run_film_chain_controlled(&p, &mut || true).unwrap();
            let m = raw.data.iter().fold(0f32, |a, &v| a.max(v as f32));
            for (headroom_ev, boost_ev) in [(0., 0.7), (0.42, 0.), (0.42, 0.7)] {
                let hp = crate::HighlightBoostGpuParams {
                    max_raw_override: None, headroom_ev, headroom_from_ev: -3.,
                    headroom_to_ev: -0.1, boost_ev, boost_range: 2., protect_ev: 0.4,
                };
                p.highlight_boost = Some(hp);
                let expected = gpu.try_run_film_chain_controlled(&p, &mut || true).unwrap();
                p.highlight_boost = Some(crate::HighlightBoostGpuParams { max_raw_override: Some(m), ..hp });
                let actual = gpu.try_run_film_chain_controlled(&p, &mut || true).unwrap();
                assert_eq!(actual.data, expected.data, "n={n} headroom={headroom_ev} boost={boost_ev}");
            }
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn gaussian_session_core_matches_whole_tile_at_edges_and_odd_origins() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let img = ImageBuf::from_data(71, 77, (0..71*77*3).map(|i|
            spektrafilm_math::precision::from_f64((i%213) as f64 * 0.031 - 0.08)).collect());
        let initial = gpu.thread_submits();
        for rect in [[0, 0, 0, 1], [70, 76, 1, 2], [u32::MAX, 2, 5, 5]] {
            assert!(gpu.gaussian_blur_core_session(&img, rect).is_none());
        }
        assert_eq!(initial, gpu.thread_submits());
        for rect in [[0, 0, 33, 25], [21, 18, 13, 19], [0, 7, 71, 33],
                     [18, 9, 53, 68], [70, 76, 1, 1]] {
            let [x, y, w, h] = rect;
            let mut run = gpu.gaussian_blur_core_session(&img, rect).unwrap();
            for sigma in [0., 0.4, 6., 64., 2.25] {
                let whole = gpu.gaussian_blur(&img, sigma);
                let before = gpu.thread_submits();
                let got = run(sigma);
                assert_eq!(gpu.thread_submits()-before, u64::from(sigma > 0.));
                assert_eq!([got.width, got.height], [w, h]);
                for row in 0..h {
                    let start = ((row+y)*img.width+x) as usize*3;
                    let core = &whole.data[start..start+w as usize*3];
                    let part = &got.data[(row*w*3) as usize..((row+1)*w*3) as usize];
                    assert!(core.iter().zip(part).all(|(a,b)| a.to_bits() == b.to_bits()),
                        "core {rect:?}, sigma {sigma}, row {row}");
                }
            }
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn gaussian_series_orders_alternating_maps_and_drains_cancellation() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        if !gpu.mappable_primary_buffers() { return; }
        let input = ImageBuf::from_data(53,43,(0..53*43*3).map(|i|
            spektrafilm_math::precision::from_f64((i%83) as f64 / 13.)).collect());
        let sigmas = [0.5, 2., 12., 39., 0.5];
        let expected: Vec<_> = sigmas.iter().map(|&sigma| gpu.gaussian_blur(&input, sigma)).collect();
        for stop in 0..=sigmas.len() {
            let count = std::cell::Cell::new(0);
            let before = gpu.thread_submits();
            let done = gpu.gaussian_blur_series(&input).unwrap()(&sigmas,
                &mut || count.get() < stop || stop == sigmas.len(), &mut |map| {
                let current = &expected[count.get()].data;
                assert_eq!(map.len(), current.len());
                assert!(map.iter().zip(current).all(|(a,b)| a.to_bits() == (*b as f32).to_bits()));
                count.set(count.get()+1);
            });
            assert_eq!(count.get(), stop);
            assert_eq!(done, stop == sigmas.len());
            let submitted = if stop == 0 { 0 } else { (stop+1).min(sigmas.len()) };
            assert_eq!(gpu.thread_submits() - before, submitted as u64);
            assert!(gpu.is_healthy() && !gpu.completion_uncertain());
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn gaussian_session_keeps_input_and_waits_for_every_component() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        for seed in [29, 41] {
            let input = ImageBuf::from_data(53,43,(0..53*43*3).map(|i|
                spektrafilm_math::precision::from_f64((i%seed) as f64 / 13.)).collect());
            let mut shared = gpu.gaussian_blur_session(&input).unwrap();
            for sigma in [0.,0.4,2.,12.,39.,0.4] {
                let ordinary = gpu.gaussian_blur(&input,sigma);
                let n = gpu.thread_submits();
                let c = gpu.thread_preview_counts();
                let output = shared(sigma);
                let submitted = u64::from(sigma > 0.);
                assert_eq!(gpu.thread_submits()-n,submitted);
                assert_eq!(gpu.thread_preview_counts()[0]-c[0],submitted);
                assert_eq!(output.data,ordinary.data);
                // Intervening dispatches cannot see or replace the input.
                assert!(gpu.is_healthy() && !gpu.completion_uncertain());
            }
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn hd_empty_dir_and_grain_keep_checkpoints_and_negative_taps() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (w, h) = (39, 57);
        let rect = [0, 0, w, h];
        let input: Vec<f32> = (0..w*h*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let frame = crate::PreviewSource::new(&input, w, h).unwrap();
        let mut p = glare_fence_fixture(&input, w, h);
        p.defer_gamut_to_cpu = false;
        p.multiscale_origin = Some([0, 0]);
        p.dir_couplers = None;
        p.grain = None;
        let before = gpu.thread_submits();
        let expected = gpu.try_preview_rgb(&p, &mut || true).unwrap();
        let reference = gpu.thread_submits() - before;
        let mut output = vec![f32::NAN; input.len()];
        for (cancel, capture) in [(Some(2), false), (Some(3), false), (None, false), (None, true)] {
            let scope = gpu.preview_tile_scope(1, if capture { u64::from(w*h)*12 } else { 0 }, None);
            let mut tile = frame.tile(rect, rect, &mut output).unwrap();
            let mut work = p.clone();
            work.image = crate::ChainImage::Preview(tile.input());
            let mut density = 0;
            let before = gpu.thread_submits();
            let result = gpu.try_preview_into(&work, &mut tile, &mut || {
                assert!(gpu.execution.try_lock().is_ok());
                if gpu.thread_resident_progress().is_some_and(|v| v.stage == ResidentStage::FilmDensity) {
                    density += 1;
                }
                Some(density) != cancel
            });
            assert_eq!(scope.finish().is_some(), capture);
            assert!(gpu.is_healthy() && !gpu.completion_uncertain());
            if let Some(stop) = cancel {
                assert_eq!(density, stop);
                assert!(result.is_none() && output.iter().all(|v| v.is_nan()));
                continue;
            }
            result.unwrap();
            assert_eq!(density, if capture { 2 } else { 3 });
            assert_eq!(gpu.thread_submits() - before, reference - if capture { 1 } else { 2 });
            assert!(output.iter().zip(&expected.data).all(|(a,b)| a.to_bits() == b.to_bits()));
        }
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    fn hd_compact_matches_full_dir_grain_and_strided_destination_at_every_edge() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (fw,fh) = (3072,100);
        let (x,y,w,h) = (2751,13,173,83);
        let data: Vec<f32> = (0..fw*fh*3).map(|i| (i%97) as f32/91.+0.001).collect();
        let frame = crate::PreviewSource::new(&data,fw,fh).unwrap();
        let mut packed = vec![];
        for top in y..y+h {
            let start = ((top*fw+x)*3) as usize;
            packed.extend_from_slice(&data[start..start+(w*3) as usize]);
        }
        let mut p = glare_fence_fixture(&packed,w,h);
        p.multiscale_origin = Some([x,y]);
        p.camera_lens_blur_px = None;
        p.defer_gamut_to_cpu = false;
        p.halation.as_mut().unwrap().halation_first_sigma_px = 5.71;
        p.dir_couplers.as_mut().unwrap().diffusion_tail_px = 17.5;
        let g = p.grain.as_mut().unwrap();
        g.pixel_offset = fw*y + x;
        g.full_width = fw;
        let before = gpu.thread_submits();
        let baseline = gpu.run_film_chain_controlled(&p, &mut || true).unwrap();
        let full_submits = gpu.thread_submits() - before;
        let mut output = vec![f32::NAN; data.len()];
        let scope = gpu.preview_tile_scope(1,0,None);
        let mut tile = frame.tile([x,y,w,h],[x,y,35,25],&mut output).unwrap();
        let mut work = p.clone();
        work.image = crate::ChainImage::Preview(tile.input());
        let mut cancelled = false;
        assert!(gpu.try_preview_into(&work, &mut tile, &mut || {
            assert!(gpu.execution.try_lock().is_ok());
            cancelled = gpu.thread_resident_progress().is_some_and(|v| v.stage == ResidentStage::Dir);
            !cancelled
        }).is_none());
        assert!(cancelled && scope.finish().is_none());
        assert!(output.iter().all(|v| v.is_nan()));
        assert!(gpu.is_healthy() && !gpu.completion_uncertain());
        let scope = gpu.preview_tile_scope(3,0,None);
        for [l,t,cw,ch] in [[0,0,35,25],[45,52,21,13],[144,64,29,19]] {
            let mut tile = frame.tile([x,y,w,h],[x+l,y+t,cw,ch],&mut output).unwrap();
            let mut work = p.clone();
            work.image = crate::ChainImage::Preview(tile.input());
            let compact = FinishRegion::for_preview(&work,&tile,&preview_tiles::Tile::default()).unwrap();
            assert_eq!(compact.core[2..],[cw,ch]);
            assert!(tile.region_core().is_none());
            let n = gpu.thread_submits();
            let counts = gpu.thread_preview_counts();
            gpu.try_preview_into(&work,&mut tile,&mut || true).unwrap();
            assert!(!tile.supports_original_patch());
            let submits = gpu.thread_submits() - n;
            assert!(submits < full_submits);
            assert_eq!(gpu.thread_preview_counts()[3]-counts[3],1);
            assert_eq!(gpu.thread_preview_counts().iter().zip(counts)
                .map(|(after,before)| after-before).sum::<u64>(),submits);
            for row in 0..ch {
                let index = (((t+row)*w+l)*3) as usize;
                let start = (((t+y+row)*fw+x+l)*3) as usize;
                for (a,b) in output[start..start+(cw*3) as usize].iter().zip(&baseline.data[index..]) {
                    assert_eq!(a.to_bits(),(*b as f32).to_bits(),"offset=({l},{t}) row={row}");
                }
            }
        }
        assert!(scope.finish().is_none());
        assert!(output[0].is_nan());
        // Captured negatives remain full expanded surfaces, independent
        // of the visible core. A subsequent replay can request any core.
        let bytes = u64::from(w*h)*12;
        let scope = gpu.preview_tile_scope(1,bytes,None);
        let mut tile = frame.tile([x,y,w,h],[x+3,y+5,5,7],&mut output).unwrap();
        let mut work = p.clone();
        work.image = crate::ChainImage::Preview(tile.input());
        gpu.try_preview_into(&work,&mut tile,&mut || true).unwrap();
        let negative = scope.finish().unwrap();
        assert_eq!(negative.bytes(),bytes);
        let scope = gpu.preview_tile_scope(1,bytes,Some(negative));
        assert!(scope.replaying());
        let mut tile = frame.tile([x,y,w,h],[x,y,w,h],&mut output).unwrap();
        let mut work = p.clone();
        work.image = crate::ChainImage::Preview(tile.input());
        gpu.try_preview_into(&work,&mut tile,&mut || true).unwrap();
        assert_eq!(scope.finish().unwrap().bytes(),bytes);
        for row in 0..h {
            let start = (((y+row)*fw+x)*3) as usize;
            let index = (row*w*3) as usize;
            for (a,b) in output[start..start+(w*3) as usize].iter().zip(&baseline.data[index..]) {
                assert_eq!(a.to_bits(),(*b as f32).to_bits(),"replay row={row}");
            }
        }
    }

    #[test]
    fn export_scatter_extends_original_edges_and_matches_offset_tiles() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        // The right and bottom cells are partial at both 2x and 4x.
        let (w, h) = (257, 259);
        let sample = |x: u32, y: u32| [
            if x == 0 || x + 1 == w { 1. } else { 0.01 },
            if y == 0 || y + 1 == h { 1. } else { 0.01 },
            ((x * 37 + y * 89) % 251) as f32 / 251.,
        ];
        for sigma in [9.5915, 19.183] {
            let render = |ox: u32, oy: u32, fast: bool| {
                let (tw, th) = (w - ox, h - oy);
                let data: Vec<f32> = (oy..h).flat_map(|y| (ox..w).flat_map(move |x| sample(x, y))).collect();
                let mut p = glare_fence_fixture(&data, tw, th);
                p.stop_after = crate::ChainStop::FilmLog;
                p.multiscale_origin = Some([ox, oy]);
                p.camera_lens_blur_px = None;
                let hp = p.halation.as_mut().unwrap();
                hp.scatter_amount = 1.;
                hp.scatter_core_px = 1.98;
                hp.scatter_tail_px = sigma;
                hp.scatter_tail_weight = [0.78; 3];
                hp.halation_amount = 0.;
                let partial = fast.then_some(ExportReadback::Log([0, 0, tw, th]));
                gpu.run_film_chain_capture_controlled_impl::<false>(
                    &p, None, partial, None, &mut || true,
                ).unwrap()
            };
            let reference = render(0, 0, false);
            let fast = render(0, 0, true);
            for (x, y, c) in [(0, 99, 0), (4, 99, 0), (w-5, 99, 0), (w-1, 99, 0),
                              (99, 0, 1), (99, 4, 1), (99, h-5, 1), (99, h-1, 1)] {
                let linear = |img: &ImageBuf| 10f64.powf(img.get(x, y)[c] as f64);
                let (actual, expected) = (linear(&fast), linear(&reference));
                assert!((actual - expected).abs() < 0.01, "sigma={sigma} ({x},{y}): {actual} vs {expected}");
            }
            let (ox, oy) = (61, 63);
            let tile = render(ox, oy, true);
            let halo = fir_blur_radius(sigma);
            for y in oy + halo..h {
                for x in ox + halo..w {
                    for (v, expected) in tile.get(x-ox, y-oy).into_iter().zip(fast.get(x, y)) {
                        assert!((v - expected).abs() < 1e-5, "tile mismatch at ({x},{y}), sigma={sigma}");
                    }
                }
            }
        }
    }

    #[test]
    fn export_finish_region_accounts_for_grain_support_and_falls_back() {
        let input = vec![0.25; 80 * 60 * 3];
        let mut p = glare_fence_fixture(&input, 80, 60);
        let core = [11, 15, 29, 21];
        // sigma 0.65 has a two-pixel FIR radius plus the two-pixel guard.
        let plan = FinishRegion::plan(&p, core).unwrap();
        assert_eq!(plan.window, [7, 11, 37, 29]);
        assert_eq!(plan.core, [4, 4, 29, 21]);
        let edge = FinishRegion::plan(&p, [0, 52, 9, 8]).unwrap();
        assert_eq!(edge.window, [0, 48, 13, 12]);
        assert!(FinishRegion::plan(&p, [1, 1, 78, 58]).is_none());
        assert!(FinishRegion::plan(&p, [u32::MAX, 0, 9, 8]).is_none());
        p.grain.as_mut().unwrap().grain_blur = 2.5;
        assert_eq!(FinishRegion::plan(&p, core).unwrap().window, [1, 5, 49, 41]);
        p.grain.as_mut().unwrap().microstructure = Some([0.1, 1.0]);
        assert!(FinishRegion::plan(&p, core).is_none());
        p.grain = None;
        assert_eq!(FinishRegion::plan(&p, core).unwrap().window, core);
        p.scanner_lens_blur_px = Some(1.0);
        assert!(FinishRegion::plan(&p, core).is_none());
        p.scanner_lens_blur_px = None;
        p.defer_gamut_to_cpu = false;
        assert!(FinishRegion::plan(&p, core).is_none());
        p.defer_gamut_to_cpu = true;
        p.stop_after = crate::ChainStop::FilmLog;
        assert!(FinishRegion::plan(&p, core).is_none());
    }

    #[test]
    fn dir_grid_keeps_both_bilinear_taps_and_vertical_support() {
        for factor in [1, 2, 4] {
            for phase in 0..factor {
                for start in [0, 1, 16, 37, 96, 126] {
                    for len in [1, 7, 16, 31, 72] {
                        let len = len.min(127 - start);
                        let grid = (127u32 + phase).div_ceil(factor);
                        for radius in [0, 3, 19, 256] {
                            let (packed, h, v) = dir_blur_grid(
                                [start, start, len, len], [grid; 2], [phase; 2], factor, radius,
                            );
                            let x = packed & 65535;
                            let y = packed >> 16;
                            let top = y.saturating_sub(radius);
                            for pos in start..start + len {
                                let cell = ((pos + phase) as f32 + 0.5) / factor as f32 - 0.5;
                                for target in [cell.floor(), cell.ceil()] {
                                    let tap = (target as u32).min(grid - 1);
                                    assert!((x..x + v.0 * 16).contains(&tap));
                                    assert!((y..y + v.1 * 16).contains(&tap));
                                    assert!(tap.saturating_sub(radius) >= top);
                                    assert!((tap + radius).min(grid - 1) < top + h.1 * 16);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn dir_window_matches_uncropped_render_and_density_samples() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (w, h) = (173, 137);
        let input: Vec<_> = (0..w*h*3).map(|i| ((i * 89) % 401) as f32 / 100. - 2.).collect();
        let mut p = glare_fence_fixture(&input, w, h);
        p.start_at = crate::ChainStart::FilmLog;
        p.grain = None;
        for (origin, sigma) in [(None, 2.7), (Some([5, 11]), 13.0), (Some([11, 6]), 24.0)] {
            p.multiscale_origin = origin;
            let dir = p.dir_couplers.as_mut().unwrap();
            dir.diffusion_size_px = sigma;
            dir.diffusion_tail_px = sigma;
            for core in [[0, 0, 35, 25], [71, 65, 17, 19], [144, 117, 29, 20], [96, 93, 1, 1]] {
                let [x, y, width, height] = core;
                let mut tap = crate::FilmDensityCapture {
                    samples: vec![
                        crate::FilmDensitySample { index: 0, x, y },
                        crate::FilmDensitySample { index: 1, x: x + width - 1, y: y + height - 1 },
                    ], result: None,
                };
                let full = gpu.run_film_chain_capture_controlled(&p, Some(&mut tap), &mut || true).unwrap();
                let expected = tap.result.take().unwrap();
                let crop = gpu.try_run_export_tile_controlled(
                    &p, core, Some(&mut tap), &mut || true,
                ).unwrap();
                assert_eq!(tap.result.take().unwrap(), expected);
                for row in 0..height {
                    for col in 0..width {
                        assert_eq!(crop.get(col, row).map(|v| v.to_bits()),
                            full.get(x + col, y + row).map(|v| v.to_bits()));
                    }
                }
            }
        }
    }

    #[test]
    fn export_finish_region_keeps_grain_coordinates_and_full_density_tap() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (w, h) = (47, 37);
        let input: Vec<_> = (0..w*h*3).map(|i| 0.01 + (i % 97) as f32 / 113.).collect();
        let mut p = glare_fence_fixture(&input, w, h);
        let grain = p.grain.as_mut().unwrap();
        grain.pixel_offset = 23 * 99 + 19;
        grain.full_width = 99;
        let mut tap = crate::FilmDensityCapture {
            samples: vec![
                crate::FilmDensitySample { index: 0, x: 0, y: 0 },
                crate::FilmDensitySample { index: 1, x: 17, y: 12 },
                crate::FilmDensitySample { index: 2, x: w - 1, y: h - 1 },
            ],
            result: None,
        };
        for start in [crate::ChainStart::Rgb, crate::ChainStart::FilmLog] {
            p.start_at = start;
            let before = gpu.thread_submits();
            let full = gpu.run_film_chain_capture_controlled(&p, Some(&mut tap), &mut || true).unwrap();
            let batches = gpu.thread_submits() - before;
            let expected = tap.result.take().unwrap();
            for core in [[9, 8, 17, 13], [0, 0, 17, 13], [40, 31, 7, 6]] {
                let [x, y, width, height] = core;
                let before = gpu.thread_submits();
                let packed = gpu.try_run_export_tile_controlled(
                    &p, core, Some(&mut tap), &mut || true,
                ).unwrap();
                assert_eq!(gpu.thread_submits() - before, batches);
                assert_eq!(tap.result.as_ref(), Some(&expected));
                assert_eq!((packed.width, packed.height), (width, height));
                for row in 0..height {
                    for col in 0..width {
                        assert_eq!(packed.get(col, row), full.get(x + col, y + row));
                    }
                }
            }
            assert!(gpu.try_run_export_tile_controlled(
                &p, [9, 8, 17, 13], Some(&mut tap), &mut || false,
            ).is_none());
            assert!(tap.result.is_none());
        }
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    fn optical_fusions_match_separate_passes_every_bit_including_core_and_late_fallback() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (w, h) = (73, 49);
        let source = crate::ExportInput::from((0..w*h*3)
            .map(|i| ((i * 73) % 257) as f32 / 219.0 - 0.03).collect::<Vec<_>>());
        let grid = crate::SpectralGrid { size: 9, low: [-0.01; 3], high: [1.1; 3] };
        let mono = [[0.29; 3]; 81];
        let gamut = crate::GamutGpuParams {
            mode: 3, knee: [0.7, 1.2, 1.1], lightness: Some([0.7, 1., 1.4]),
            l_white: 100., l_min: 0., l_max: 100.,
            cmax: &[14., 13., 15., 14., 12., 11., 13., 14.], n_l: 2, n_h: 4,
        };
        let mut variants = 0;
        for mode in 0..6 {
            let mut p = glare_fence_fixture(&source, w, h);
            p.multiscale_origin = Some([2, 3]);
            p.camera_lens_blur_px = None;
            p.scan_film = mode == 1 || mode == 2 || mode == 4;
            if mode == 2 { p.film_channel_density = &mono; }
            if mode == 2 || mode == 4 { p.dir_couplers = None; }
            if mode == 1 || mode == 4 { p.halation = None; }
            p.grain.as_mut().unwrap().grain_blur = if mode % 2 == 0 { 1.5 } else { 0.65 };
            p.print_grid = Some(grid);
            p.scan_grid = Some(grid);
            if mode == 3 { p.print_grid.as_mut().unwrap().size = 129; }
            if mode == 4 { p.scan_grid.as_mut().unwrap().size = 129; }
            for display in [false, true] {
                p.defer_gamut_to_cpu = !display;
                p.output_cctf_encoding = display;
                p.gamut = display.then(|| gamut.clone());
                for rect in [[12, 14, 27, 15], [0, 0, 1, 5], [w - 2, h - 1, 2, 1]] {
                    let run = || gpu.try_export_rgb(&p, rect, &source, None, &mut ||true).unwrap();
                    SEPARATE_LOOKUPS.with(|f| f.set(true));
                    let baseline = run();
                    SEPARATE_LOOKUPS.with(|f| f.set(false));
                    let actual = run();
                    let bits = LOOKUP_FUSIONS.with(std::cell::Cell::get);
                    variants |= bits;
                    assert_eq!((actual.width, actual.height), (rect[2], rect[3]));
                    assert_eq!(actual.data.len(), baseline.data.len());
                    for (i, (a, b)) in actual.data.iter().zip(&baseline.data).enumerate() {
                        assert_eq!(a.to_bits(), b.to_bits(),
                            "mode={mode} display={display} rect={rect:?} idx={i} fusions={bits:#b} {a} vs {b}");
                    }
                    assert_eq!(bits & 3, 3);
                    if mode <= 2 {
                        assert_eq!(bits & 8, 8, "halo was not trimmed in the lookup");
                        assert_eq!(bits & 4 != 0, display);
                    }
                }
            }
        }
        assert_eq!(variants, 31, "all fused dispatches must be exercised");
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    fn owned_profile_hits_require_actual_slices_and_live_generation() {
        use std::sync::Arc;
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let input = [0.36f32; 3 * 9 * 7];
        let mut p = glare_fence_fixture(&input, 9, 7);
        let grid = Some(crate::SpectralGrid { size: 9, low: [-0.1; 3], high: [2.5; 3] });
        p.print_grid = grid;
        p.scan_grid = grid;
        let run = |p: &crate::FilmChainParams<'_>| gpu.run_film_chain(p).data;
        let expected = run(&p);
        let profile = Arc::new(crate::PreparedGpuProfile {
            film_log_exp: p.film_log_exposure.to_vec(),
            film_curves_norm: p.film_density_curves_normalized.to_vec(),
            film_channel_density: p.film_channel_density.to_vec(),
            film_base_density: p.film_base_density.to_vec(),
            print_illuminant: p.print_illuminant.to_vec(),
            print_sens: p.print_sensitivity.to_vec(),
            print_log_exp: p.print_log_exposure.to_vec(),
            print_curves: p.print_density_curves.to_vec(),
            print_channel_density: p.print_channel_density.to_vec(),
            print_base_density: p.print_base_density.to_vec(),
            viewing_illu: p.viewing_illuminant.to_vec(),
            dir_curves: Some(Arc::from(p.dir_couplers.as_ref().unwrap().density_curves_0)),
            ..Default::default()
        });
        let owner = crate::PreparedGpuTables::for_profile(None, None, profile.clone());
        p.prepared_tables = Some(&owner);
        p.film_log_exposure = &profile.film_log_exp;
        p.film_density_curves_normalized = &profile.film_curves_norm;
        p.film_channel_density = &profile.film_channel_density;
        p.film_base_density = &profile.film_base_density;
        p.print_illuminant = &profile.print_illuminant;
        p.print_sensitivity = &profile.print_sens;
        p.print_log_exposure = &profile.print_log_exp;
        p.print_density_curves = &profile.print_curves;
        p.print_channel_density = &profile.print_channel_density;
        p.print_base_density = &profile.print_base_density;
        p.viewing_illuminant = &profile.viewing_illu;
        p.dir_couplers.as_mut().unwrap().log_exposure = &profile.film_log_exp;
        p.dir_couplers.as_mut().unwrap().density_curves_0 = profile.dir_curves.as_deref().unwrap();
        assert_eq!(run(&p), expected);
        let roles = ["film_log_exp", "film_curves", "print_log_exp", "print_curves",
            "dir_density_log_exp", "dir_density_curves_0", "print_bands", "scan_bands",
            "print_pchip", "scan_pchip"];
        for role in roles { assert!(gpu.tables.test_owned(role, &owner), "{role}"); }
        let get = |role| gpu.tables.test_buffer(role).unwrap();
        let buffers = roles.map(get);
        assert_eq!(run(&p), expected);
        assert_eq!(roles.map(get), buffers);
        let scan = get("scan_pchip");
        let print = get("print_pchip");
        let mut changed = p.clone();
        changed.preflash[0] += 0.3;
        assert_ne!(run(&changed), expected);
        assert_ne!(get("print_pchip"), print);
        assert_eq!(get("scan_pchip"), scan);
        let mut edited = profile.clone();
        Arc::make_mut(&mut edited).print_channel_density.fill([0.6; 3]);
        let mut changed = p.clone();
        changed.print_channel_density = &edited.print_channel_density;
        assert_ne!(run(&changed), expected);
        assert!(!gpu.tables.test_owned("scan_pchip", &owner));
        assert_ne!(get("scan_pchip"), scan);
        let mut changed = p.clone();
        let different = [[0.1; 3]; 4];
        changed.print_density_curves = &different;
        assert_ne!(run(&changed), expected);
        assert!(!gpu.tables.test_owned("print_curves", &owner));
        assert_eq!(run(&p), expected);
        for role in roles { assert!(gpu.tables.test_owned(role, &owner), "{role}"); }
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    fn optical_grids_reuse_invalidate_and_cancel_without_stale_pixels() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (w, h) = (31, 19);
        let input: Vec<_> = (0..w*h*3).map(|i| 0.01 + (i%211) as f32 / 200.).collect();
        let mut p = glare_fence_fixture(&input, w, h);
        let run = |p: &crate::FilmChainParams<'_>| gpu.run_film_chain(p).data;
        let expected = run(&p);
        let grid = crate::SpectralGrid { size: 33, low: [-0.1; 3], high: [2.5; 3] };
        p.print_grid = Some(grid);
        p.scan_grid = Some(grid);
        // A cancelled batch must not publish any partially generated grid.
        let stopped = gpu.run_film_chain_controlled(&p, &mut || {
            !gpu.thread_resident_progress().is_some_and(|v| v.stage == ResidentStage::Print)
        });
        assert!(stopped.is_none());
        assert!(gpu.tables.test_buffer("print_pchip").is_none());
        let actual = run(&p);
        let error = actual.iter().zip(&expected)
            .map(|(x,y)| (*x as f64 - *y as f64).abs()).fold(0.0, f64::max);
        assert!(error < 0.0001 && actual.iter().all(|x| x.is_finite()), "{error}");
        let get = |slot| gpu.tables.test_buffer(slot).unwrap();
        let print = get("print_pchip");
        let scan = get("scan_pchip");
        let curve = get("film_curves");
        assert_eq!(run(&p), actual);
        assert_eq!(get("print_pchip"), print);
        assert_eq!(get("scan_pchip"), scan);
        assert_eq!(get("film_curves"), curve);
        p.preflash[0] += 0.4;
        assert_ne!(run(&p), actual);
        assert_ne!(get("print_pchip"), print);
        assert_eq!(get("scan_pchip"), scan);
        p.preflash[0] = 0.01;
        assert_eq!(run(&p), actual);
        p.scan_normalization *= 1.1;
        assert_ne!(run(&p), actual);
        assert_ne!(get("scan_pchip"), scan);
        // Unsupported sizes retain the original, fully spectral result.
        p.scan_normalization = 10.;
        p.print_grid = Some(crate::SpectralGrid { size: 129, ..grid });
        p.scan_grid = None;
        assert_eq!(run(&p), expected);
    }

    #[test]
    fn disabled_optical_passes_do_not_submit_blurs() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let data = [0.3f32; 3*17*9];
        let mut p = glare_fence_fixture(&data, 17, 9);
        // The batched path fences once per H+V pair. Scatter has two
        // Gaussian jobs and the conventional three-bounce stack has three.
        let mut batches = Vec::new();
        for (scatter, halo) in [(0.,0.),(0.25,0.),(0.,0.3),(0.25,0.3)] {
            let hp = p.halation.as_mut().unwrap();
            hp.halation_amount = halo;
            hp.halation_a_tot = [halo*0.1; 3];
            hp.scatter_amount = scatter;
            let before = gpu.thread_submits();
            let out = gpu.run_film_chain(&p);
            assert!(out.data.iter().all(|v| v.is_finite()));
            batches.push(gpu.thread_submits() - before);
        }
        let base = batches[0];
        assert_eq!(batches, [base, base+2, base+3, base+5]);
    }

    #[test]
    fn preview_halation_axis_bounds_input_and_consumed_taps_separately() {
        let pair = WgpuBackend::preview_pair_fits;
        assert_eq!(pair([512,512],[500,500],4), !cfg!(feature="resource-audit"));
        assert!(!pair([512,512],[500,500],128));
        let split = WgpuBackend::preview_resident_pair_fits;
        assert_eq!(split([512,512],[500,500],128), !cfg!(feature="resource-audit"));
        assert!(!split([512,512],[500,500],2048));
        assert!(!split([1024,513],[1,1],1));
        assert!(!split([100,10],[101,1],1));
        assert!(!split([0,8],[0,0],u32::MAX));
        assert!(!pair([1024,513],[1,1],1));
        assert!(!pair([100,10],[101,1],1));
        assert!(!pair([0,8],[0,0],u32::MAX));
        let lines = WgpuBackend::preview_halation_axis_lines;
        for (span, kept, radius) in [(1,1,0), (507,483,12), (997,130,433), (1536,130,871),
                                     (1871,129,872), (512*1024,1,1)] {
            let n = u64::from(lines(span, kept, radius).unwrap());
            let fits = |count| count * u64::from(span) <= 512*1024
                && count * u64::from(kept) * (2*u64::from(radius)+1) <= 64_000_000;
            assert!(n > 0 && fits(n) && !fits(n+1));
        }
        // Widest 8 mm 800T channel at 50 MP. No work on unused halo outputs.
        let old = 64_000_000 / (1536 * (2*871+1));
        assert!(lines(1536,130,871).unwrap() >= 10 * old);
        for (span, kept, radius) in [(0,0,0), (10,0,1), (42,43,3), (512*1024+1,1,0),
                                     (1,1,u32::MAX), (u32::MAX,u32::MAX,u32::MAX)] {
            assert_eq!(lines(span, kept, radius), None);
        }
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    fn export_vertical4_only_admits_aligned_clamped_long_passes() {
        let base=[512,256,14,0,0,3,512,128,0,65536,0,0];
        assert!(WgpuBackend::export_axis4(&base).is_some());
        for (field,value) in [(0,511),(2,11),(3,1),(4,1),(6,511),(8,1),(9,65535),(9,32764)] {
            let mut bad=base;
            bad[field]=value;
            assert!(WgpuBackend::export_axis4(&bad).is_none());
        }
        let horizontal=[512,256,14,1,0,0,512,256,4,65536,0,0];
        assert!(WgpuBackend::export_axis4(&horizontal).is_some());
        for (field,value) in [(0,511),(2,11),(3,2),(4,1),(5,4),(6,511),(7,255),(8,1),(9,65535),(9,32764)] {
            let mut bad=horizontal;
            bad[field]=value;
            assert!(WgpuBackend::export_axis4(&bad).is_none());
        }
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_export_halation_axis_rolling_window_matches_every_grid_and_edge() {
        let gpu=WgpuBackend::new().expect("Vulkan required");
        let _scope=gpu.preview_constants_scope();
        const BUDGET:u64=32<<20;
        // Aligned 1x, 2x and 4x grids, an 8mm lobe spanning both edges,
        // narrow and odd rows, and both sides of the radius threshold.
        for (w,h,sigma) in [
            (6144,9,5.18),(3072,15,7.7),(1536,32,66.35),(1536,23,290.3),
            (32,1024,66.35),(28,1200,8.),(513,71,8.),(512,73,3.6),(512,73,4.),
        ] {
            let data:Vec<f32>=(0..w*h).map(|i| if i%w==0 || i%w==w-1 || i==w*h/2 {256.}
                else {((i*19+i/w*27)%199) as f32/70.-0.25}).collect();
            let reference=gpu.physical_blur_axis(&data,w,h,sigma,true,BUDGET,&mut ||true).unwrap();
            let actual=gpu.export_physical_blur_axis(&data,w,h,sigma,true,[0,w],None,
                BUDGET,&mut ||true,(3,1)).unwrap();
            assert!(reference.iter().map(|v|v.to_bits()).eq(actual.iter().map(|v|v.to_bits())),
                "horizontal FIR mismatch at {w}x{h} sigma={sigma}");
        }
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_export_halation_axis_keeps_history_and_yields_between_fences() {
        let gpu=WgpuBackend::new().expect("Vulkan required");
        let _scope=gpu.preview_constants_scope();
        const BUDGET:u64=32<<20;
        // First and last full-width vectors, a partly carried prefix,
        // and the scalar fallback both exercise an interior fence.
        for (w,h,sigma,head,tail,start,len) in [
            (604,628,36.0,0,0,0,628),
            (604,628,36.0,111,47,39,523),
            (603,628,36.0,107,52,23,575),
            (512,128,5.0,128,0,0,128),
        ] {
            let data:Vec<f32>=(0..w*h).map(|i| (i*19%139) as f32/47.-0.25).collect();
            let hor=gpu.physical_blur_axis(&data,w,h,sigma,true,BUDGET,&mut ||true).unwrap();
            let reference=gpu.physical_blur_axis(&hor,w,h,sigma,false,BUDGET,&mut ||true).unwrap();
            let mut input=data;
            input[..(head*w) as usize].copy_from_slice(&hor[..(head*w) as usize]);
            let run=|check:&mut dyn FnMut()->bool|gpu.export_physical_blur_axis(
                &input,w,h,sigma,false,[start,len],Some([head,tail]),BUDGET,check,(0,1));
            let r=crate::back_reflection_fir_radius(sigma).unwrap();
            let cap=(256_000_000/(2*r+1)) & !3;
            let fences=((h-head+len)*w).div_ceil(cap);
            let before=gpu.thread_submits();
            assert!(run(&mut || gpu.thread_submits()==before).is_none());
            assert_eq!(gpu.thread_submits(),before+1);
            let check_transfer=|before:[f64;3]| {
                let after=gpu.thread_transfer_ms();
                let delta=std::array::from_fn::<_,3,_>(|i|after[i]-before[i]);
                assert!(delta.iter().all(|ms|ms.is_finite() && *ms>0.));
                assert!(delta[0]>=delta[1]);
            };
            let transfer=gpu.thread_transfer_ms();
            let got=run(&mut ||true).unwrap();
            check_transfer(transfer);
            assert_eq!(gpu.thread_submits(),before+1+u64::from(fences));
            let expected=reference[(start*w) as usize..((start+len)*w) as usize].iter()
                .chain(&hor[((h-tail)*w) as usize..]);
            assert!(got.iter().map(|v|v.to_bits()).eq(expected.map(|v|v.to_bits())));
            let n=len.min(cap/w);
            let transfer=gpu.thread_transfer_ms();
            let vertical=gpu.export_physical_blur_axis(&hor,w,h,sigma,false,[start,n],None,
                BUDGET,&mut ||true,(0,1)).unwrap();
            check_transfer(transfer);
            assert!(vertical.iter().map(|v|v.to_bits()).eq(
                reference[(start*w) as usize..((start+n)*w) as usize].iter().map(|v|v.to_bits())));
            assert!(gpu.is_healthy());
            eprintln!("PHYSICAL_RESIDENT_PAIR {w}x{h} head={head} tail={tail} fences={fences}");
        }
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_preview_halation_axis_split_keeps_intermediate_and_cancels_between_fences() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (baseline, words) = gpu.preview_axis_shader();
        assert_eq!(words, 8);
        let _constants = gpu.preview_constants_scope();
        let (resident, words) = gpu.preview_axis_shader();
        assert_eq!(words, 12);
        assert_ne!(baseline.as_ptr(), resident.as_ptr());
        let [w,h] = [401, 383];
        let sigma = 36.;
        let r = crate::back_reflection_fir_radius(sigma).unwrap();
        assert!(!WgpuBackend::preview_pair_fits([w,h], [w,h], r));
        assert!(WgpuBackend::preview_resident_pair_fits([w,h], [w,h], r));
        let data: Vec<f32> = (0..w*h).map(|i| (i*19%139) as f32/47. - 0.25).collect();
        let first = gpu.physical_blur_axis(&data,w,h,sigma,true,32<<20,&mut ||true).unwrap();
        let expected = gpu.physical_blur_axis(&first,w,h,sigma,false,32<<20,&mut ||true).unwrap();
        let run = |check:&mut dyn FnMut()->bool| gpu.preview_physical_pair(
            &data,[w,h],[0,0,w,h],sigma,check,[1,0]);
        let before = gpu.thread_submits();
        assert!(run(&mut || gpu.thread_submits() == before).is_none());
        assert_eq!(gpu.thread_submits(), before + 1);
        let result = run(&mut || true).unwrap();
        assert_eq!(gpu.thread_submits(), before + 3);
        assert_eq!(result.len(), expected.len());
        assert!(result.iter().zip(expected).all(|(a,b)| a.to_bits() == b.to_bits()));
        let strip = || gpu.preview_physical_blur_axis(&data, w, h, sigma, true, [0, w],
            32 << 20, &mut || true, None).unwrap();
        let fast = strip();
        drop(_constants);
        assert_eq!(gpu.preview_axis_shader().0.as_ptr(), baseline.as_ptr());
        assert!(run(&mut || true).is_none());
        assert_eq!(fast, strip());
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_preview_halation_axis_matches_export_and_cancels() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        const BUDGET: u64 = 32 << 20;
        // Odd extents, reflected small kernels, clamp at sigma=3, and a
        // very wide support that crosses both true source boundaries.
        for (w,h,sigma) in [(43,17,0.51), (37,23,2.95), (41,19,3.0), (73,49,8.51), (13,9,290.3)] {
            let data: Vec<f32> = (0..w*h).map(|i| (i*71%109) as f32/47. - 0.8).collect();
            let hor=gpu.physical_blur_axis(&data,w,h,sigma,true,BUDGET,&mut ||true).unwrap();
            let reference=gpu.physical_blur_axis(&hor,w,h,sigma,false,BUDGET,&mut ||true).unwrap();
            let before=gpu.thread_submits();
            let pair=|check:&mut dyn FnMut()->bool|gpu.preview_physical_pair(&data,[w,h],
                [1,1,w-3,h-2],sigma,check,[0,1]);
            assert!(pair(&mut ||false).is_none());
            assert_eq!(gpu.thread_submits(),before);
            let cropped=pair(&mut ||true).unwrap();
            assert_eq!(gpu.thread_submits(),before+1);
            for y in 1..h-1 {
                for x in 1..w-2 {
                    assert_eq!(cropped[((y-1)*(w-3)+x-1) as usize].to_bits(),
                        reference[(y*w+x) as usize].to_bits());
                }
            }
            assert!(pair(&mut ||gpu.thread_submits()==before+1).is_none());
            assert!(gpu.is_healthy());
            for horizontal in [true,false] {
                let full = gpu.physical_blur_axis(&data,w,h,sigma,horizontal,BUDGET,&mut ||true).unwrap();
                let n = if horizontal { w } else { h };
                for [start,len] in [[0,1],[1,n-3],[n-3,3],[0,n]] {
                    let out = gpu.preview_physical_blur_axis(&data,w,h,sigma,horizontal,
                        [start,len],BUDGET,&mut ||true,Some((3,1))).unwrap();
                    {
                        let _constants = gpu.preview_constants_scope();
                        let fast = gpu.preview_physical_blur_axis(&data,w,h,sigma,horizontal,
                            [start,len],BUDGET,&mut ||true,Some((3,1))).unwrap();
                        assert!(fast.iter().map(|x| x.to_bits()).eq(out.iter().map(|x| x.to_bits())));
                    }
                    let mut actual = out.iter();
                    for i in 0..w*h {
                        let axis = if horizontal { i%w } else { i/w };
                        if (start..start+len).contains(&axis) {
                            assert_eq!(actual.next().unwrap().to_bits(),full[i as usize].to_bits(),
                                "sigma={sigma} horizontal={horizontal} at {i}");
                        }
                    }
                    assert_eq!(actual.next(),None);
                }
            }
        }
        let mut data = vec![0.3;17*13];
        let before = gpu.thread_submits();
        let apply = |v:&[f32], s, range, budget, check:&mut dyn FnMut()->bool|
            gpu.preview_physical_blur_axis(v,17,13,s,true,range,budget,check,None);
        for range in [[0,0],[17,1],[9,9],[u32::MAX,2]] {
            assert!(apply(&data,2.,range,BUDGET,&mut ||true).is_none());
        }
        for s in [f32::NAN,f32::INFINITY,-1.,f32::MAX] {
            assert!(apply(&data,s,[2,9],BUDGET,&mut ||true).is_none());
        }
        assert!(apply(&data[..220],2.,[2,9],BUDGET,&mut ||true).is_none());
        assert!(apply(&data,2.,[2,9],1,&mut ||true).is_none());
        assert!(apply(&data,2.,[2,9],BUDGET,&mut ||false).is_none());
        for bad in [f32::INFINITY,f32::NEG_INFINITY,f32::NAN] {
            data[220]=bad;
            assert!(apply(&data,2.,[2,9],BUDGET,&mut ||true).is_none());
        }
        assert_eq!(gpu.thread_submits(),before);
        data[220]=0.3;
        assert!(apply(&data,2.,[2,9],BUDGET,&mut ||gpu.thread_submits()==before).is_none());
        assert_eq!(gpu.thread_submits(),before+1);
        assert!(apply(&data,2.,[2,9],BUDGET,&mut ||true).is_some());
        let _constants = gpu.preview_constants_scope();
        let before = gpu.thread_submits();
        assert!(apply(&data,2.,[2,9],BUDGET,&mut ||gpu.thread_submits()==before).is_none());
        assert_eq!(gpu.thread_submits(),before+1);
        let first = apply(&data,2.,[2,9],BUDGET,&mut ||true).unwrap();
        data.fill(0.7);
        let second = apply(&data,2.,[2,9],BUDGET,&mut ||true).unwrap();
        assert_ne!(first, second);
        assert!(gpu.is_healthy());
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_preview_strided_readback_matches_packed_capture_and_replay() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (fw, fh) = (37, 21);
        let input: Vec<f32> = (0..fw*fh*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let source = crate::PreviewSource::new(&input, fw, fh).unwrap();
        let mut destination = vec![-77.; input.len()];
        let (x, y, w, h) = (4, 2, 29, 17);
        let rect = [x, y, w, h];
        let core = [x+1, y+2, w-3, h-4];
        let mut packed = Vec::new();
        for row in y..y+h {
            let i = ((row*fw+x)*3) as usize;
            packed.extend_from_slice(&input[i..i+w as usize*3]);
        }
        let mut params = glare_fence_fixture(&packed, w, h);
        params.multiscale_origin = Some([x, y]);
        params.defer_gamut_to_cpu = false;
        let grain = params.grain.as_mut().unwrap();
        grain.pixel_offset = y*fw+x;
        grain.full_width = fw;
        let size = u64::from(w*h)*12;
        let mut negative = None;
        for i in 0..3 {
            params.print_normalization_factor = 0.04 + i as f64 * 0.01;
            let packed_rgb = gpu.try_preview_rgb(&params, &mut || true).unwrap();
            let scope = gpu.preview_tile_scope(1, size, negative.take());
            assert_eq!(scope.replaying(), i != 0);
            destination.fill(-77.);
            let mut tile = source.tile(rect, core, &mut destination).unwrap();
            let mut direct = glare_fence_fixture(&packed, w, h);
            direct.image = crate::ChainImage::Preview(tile.input());
            direct.multiscale_origin = params.multiscale_origin;
            direct.defer_gamut_to_cpu = false;
            direct.grain.as_mut().unwrap().pixel_offset = y*fw+x;
            direct.grain.as_mut().unwrap().full_width = fw;
            direct.print_normalization_factor = params.print_normalization_factor;
            let submitted = gpu.thread_submits();
            let result = gpu.try_preview_into(&direct, &mut tile, &mut || {
                i != 2 || gpu.thread_resident_progress().is_none_or(|p| p.stage != ResidentStage::Output)
            });
            assert!(gpu.thread_submits() > submitted);
            negative = scope.finish();
            if i == 2 {
                assert!(result.is_none() && negative.is_none());
                break;
            }
            assert!(result.is_some() && negative.is_some());
            for row in 0..fh {
                for col in 0..fw {
                    let inside = (core[0]..core[0]+core[2]).contains(&col)
                        && (core[1]..core[1]+core[3]).contains(&row);
                    for c in 0..3 {
                        let expected = if inside {
                            packed_rgb.data[(((row-y)*w+col-x)*3+c) as usize]
                        } else { -77. };
                        assert_eq!(destination[((row*fw+col)*3+c) as usize].to_bits(), expected.to_bits());
                    }
                }
            }
        }
    }

    #[cfg(not(feature = "resource-audit"))]
    #[test]
    #[ignore = "requires serialized Vulkan execution window"]
    fn real_gpu_preview_negative_restores_exact_density_only_on_completed_tiles() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (w, h) = (29, 17);
        let input: Vec<f32> = (0..w*h*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let mut first = glare_fence_fixture(&input, w, h);
        first.multiscale_origin = Some([0, 0]);
        first.defer_gamut_to_cpu = false;
        let mut edge = glare_fence_fixture(&input[..(w*9*3) as usize], w, 9);
        edge.multiscale_origin = Some([0, h-2]);
        edge.grain.as_mut().unwrap().pixel_offset = (h-2)*w;
        edge.defer_gamut_to_cpu = false;
        let size = u64::from(w*(h+9))*12;
        let render = |p: &crate::FilmChainParams<'_>| {
            gpu.try_preview_rgb(p, &mut || true).unwrap().data
                .into_iter().map(f32::to_bits).collect::<Vec<_>>()
        };
        for (batched, edge_batched) in [(true, true), (false, false), (true, false)] {
            first.stage_batched = batched;
            edge.stage_batched = edge_batched;
            first.print_normalization_factor = 0.05;
            edge.print_normalization_factor = 0.05;
            let original = [render(&first), render(&edge)];
            let scope = gpu.preview_tile_scope(2, size, None);
            assert!(!scope.replaying());
            assert_eq!([render(&first), render(&edge)], original);
            let mut negative = scope.finish().unwrap();
            assert_eq!(negative.bytes(), size);
            assert!(gpu.can_replay_preview(&negative, 2, size));
            assert!(!gpu.can_replay_preview(&negative, 1, size));
            assert!(!gpu.can_replay_preview(&negative, 2, size - 4));
            for scale in [1.5, 0.78] {
                first.print_normalization_factor = 0.05 * scale;
                edge.print_normalization_factor = 0.05 * scale;
                let full = [render(&first), render(&edge)];
                assert_ne!(full, original);
                let scope = gpu.preview_tile_scope(2, size, Some(negative));
                assert!(scope.replaying() && gpu.replaying_preview_negative());
                let ms = gpu.thread_preview_ms();
                let before = gpu.thread_submits();
                assert_eq!([render(&first), render(&edge)], full);
                let expected = 2 + 2 * u64::from(batched) + 2 * u64::from(edge_batched);
                assert_eq!(gpu.thread_submits() - before, expected);
                assert_eq!(&ms[..5], &gpu.thread_preview_ms()[..5]);
                negative = scope.finish().unwrap();
                assert!(!gpu.replaying_preview_negative());
            }
            let scope = gpu.preview_tile_scope(2, size, Some(negative));
            let before = gpu.thread_submits();
            // Reject a tile even if its size matches but its origin changed.
            first.multiscale_origin = Some([0, 1]);
            assert!(gpu.try_preview_rgb(&first, &mut || true).is_none());
            first.multiscale_origin = Some([0, 0]);
            assert_eq!(gpu.thread_submits(), before);
            assert!(scope.finish().is_none());
        }
        first.stage_batched = true;
        let full = render(&first);
        let scope = gpu.preview_tile_scope(2, size, None);
        assert_eq!(render(&first), full);
        assert!(scope.finish().is_none());
        let scope = gpu.preview_tile_scope(2, size - 4, None);
        assert_eq!(render(&first), full);
        render(&edge);
        assert!(scope.finish().is_none());
        let scope = gpu.preview_tile_scope(1, u64::from(w*h)*12, None);
        assert!(gpu.try_preview_rgb(&first, &mut || {
            gpu.thread_resident_progress().is_none_or(|v| v.stage != ResidentStage::Grain)
        }).is_none());
        assert!(scope.finish().is_none());
        assert_eq!(render(&first), full);

        // A dropped scope may not leak pixels or block later captures.
        let bytes = u64::from(w*h)*12;
        let scope = gpu.preview_tile_scope(1, bytes, None);
        assert_eq!(render(&first), full);
        let old = scope.finish().unwrap();
        let scope = gpu.preview_tile_scope(1, bytes, Some(old));
        assert!(gpu.replaying_preview_negative());
        drop(scope);
        assert!(!gpu.replaying_preview_negative());
        let scope = gpu.preview_tile_scope(1, 0, None);
        assert_eq!(render(&first), full);
        assert!(scope.finish().is_none());
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    fn preview_batch_limits_preserve_long_and_physical_kernels() {
        use preview_tiles::Batches;
        let mut p = glare_fence_fixture(&[0.1; 3], 1, 1);
        p.multiscale_origin = Some([0, 0]);
        assert_eq!(Batches::for_tile(&p, 1), Batches::default());
        p.camera_lens_blur_px = None;
        let bounded = Batches::for_tile(&p, 1024 * 1024);
        assert!(bounded.dir && bounded.optics && !bounded.tail);
        assert_eq!(Batches::for_tile(&p, 1024 * 1024 + 1), Batches::default());
        p.scan_film = true;
        p.scan_grid = Some(crate::SpectralGrid { size: 17, low: [0.;3], high: [2.;3] });
        p.diffusion_scattered = Some(crate::DiffusionScatteredGpu {
            field: &[0.2; 3], crop: [0, 0, 1, 1], small_w: 1, small_h: 1,
            band_x0: 0, band_y0: 0, d: 1, p_s: 0.25,
        });
        let direct = Batches::for_tile(&p, 1);
        assert!(direct.camera_mix && direct.tail);
        p.camera_lens_blur_px = Some(0.5);
        assert_eq!(Batches::for_tile(&p, 1), Batches::default());
        p.camera_lens_blur_px = None;
        p.enlarger_scattered = p.diffusion_scattered;
        assert!(!Batches::for_tile(&p, 1).tail);
        p.enlarger_scattered = None;
        p.dir_couplers.as_mut().unwrap().diffusion_tail_px = 12.1;
        assert!(!Batches::for_tile(&p, 1).dir);
        p.halation.as_mut().unwrap().scatter_tail_px = 9.0;
        assert!(!Batches::for_tile(&p, 1).optics);
        p.halation.as_mut().unwrap().back_reflection = Some([crate::HalationComponentGpu {
            sigma_px: [0.5; 3], weight: [0.25; 3],
        }; 4]);
        let physical = Batches::for_tile(&p, 1);
        assert!(!physical.optics && !physical.optics_to_density && physical.camera_mix && physical.tail);
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    fn preview_join_limits_cover_35mm_mist_but_keep_heavy_work_separate() {
        use preview_tiles::Batches;
        let data = [0.1; 3];
        let source = crate::PreviewSource::new(&data, 1, 1).unwrap();
        let mut dst = [0.; 3];
        let tile = source.tile([0, 0, 1, 1], [0, 0, 1, 1], &mut dst).unwrap();
        let mut p = glare_fence_fixture(&data, 1, 1);
        p.camera_lens_blur_px = None;
        p.defer_gamut_to_cpu = false;
        p.multiscale_origin = Some([0, 0]);
        p.print_grid = Some(crate::SpectralGrid { size: 33, low: [0.; 3], high: [2.; 3] });
        p.scan_grid = p.print_grid;
        let packed = Batches::for_tile(&p, 1);
        assert!(!packed.optics_to_density && !packed.grain_to_tail);
        p.image = crate::ChainImage::Preview(tile.input());
        for (edge, pixels) in [(1536, 1152 * 862), (2048, (768 + 124) * (512 + 248))] {
            let h = p.halation.as_mut().unwrap();
            h.scatter_core_px = 2.2 * edge as f32 / 35000.;
            h.scatter_tail_px = 9.7 * edge as f32 / 35000.;
            h.halation_first_sigma_px = 65. * edge as f32 / 35000.;
            let plan = Batches::for_tile(&p, pixels);
            assert!(plan.optics_to_density && plan.grain_to_tail);
        }
        let plan = Batches::for_tile(&p, 1024 * 1024 + 1);
        assert!(!plan.optics_to_density && !plan.grain_to_tail);
        assert_eq!(Batches::for_original_finish(&p, 710 * 710), Batches {
            tail: true, grain_to_tail: true, ..Batches::default()
        });
        assert_eq!(Batches::for_original_finish(&p, 1024 * 1024 + 1), Batches::default());
        p.halation.as_mut().unwrap().halation_n_bounces = 4;
        assert!(!Batches::for_tile(&p, 1).optics_to_density);
        p.halation.as_mut().unwrap().halation_n_bounces = 3;
        p.halation.as_mut().unwrap().halation_first_sigma_px = 4.01;
        assert!(!Batches::for_tile(&p, 1).optics_to_density);
        p.grain.as_mut().unwrap().microstructure = Some([0.1, 0.2]);
        assert!(!Batches::for_tile(&p, 1).grain_to_tail);
        p.grain.as_mut().unwrap().microstructure = None;
        p.grain.as_mut().unwrap().grain_blur = 1.51;
        assert!(!Batches::for_tile(&p, 1).grain_to_tail);
        p.grain = None;
        p.scanner_lens_blur_px = Some(1.);
        assert!(!Batches::for_tile(&p, 1).grain_to_tail);
        p.scanner_lens_blur_px = None;
        p.scan_grid = None;
        assert!(!Batches::for_tile(&p, 1).grain_to_tail);
        p.multiscale_origin = None;
        assert_eq!(Batches::for_tile(&p, 1), Batches::default());
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    fn original_optics_budget_includes_reductions_rounding_and_full_size_work() {
        let quarter = Some([259, 259]);
        let half = Some([515, 515]);
        // 8192 and 4096 long-edge presets with a 1024² expanded input.
        for jobs in [
            [(5, None), (15, None), (19, quarter), (29, quarter), (37, quarter)],
            [(3, None), (9, None), (21, half), (31, half), (17, quarter)],
        ] {
            assert!(bounded_original_optics((64, 64), jobs.into_iter()));
        }
        assert!(!bounded_original_optics((64, 64), [(3, None); 5].into_iter()));
        assert!(!bounded_original_optics((64, 64), [(127, half); 3].into_iter()));
        // A partial workgroup in each dimension pushes this past the cap.
        let fits = |side| bounded_original_optics((64, 64),
            [(3, None), (5, None), (39, Some([side, side])), (39, Some([side, side]))].into_iter());
        assert!(fits(704));
        assert!(!fits(705));
    }

    #[test]
    fn hd_dir_groups_never_join_an_oversized_axis_or_exceed_the_original_bound() {
        let limit = 64*1024*1024;
        assert_eq!(dir_preview_fences([limit/8;8]),0);
        assert_eq!(dir_preview_fences([limit/2;8]),0b0101010);
        assert_eq!(dir_preview_fences([limit;8]),0b1111111);
        for isolated in 0..8 {
            let mut work = [1;8];
            work[isolated] = limit + 1;
            let mask = dir_preview_fences(work);
            let mut need = 0;
            if isolated > 0 { need |= 1 << (isolated-1); }
            if isolated < 7 { need |= 1 << isolated; }
            assert_eq!(mask,need);
        }
    }

    #[test]
    fn hd_optical_groups_account_for_every_fir_and_keep_the_density_retirement_fence() {
        let jobs = [3u64,7,37,51,61];
        assert_eq!(hd_optical_fences((32,32), jobs.into_iter(), 192 * 1024 * 1024), Some(0));
        assert_eq!(hd_optical_fences((64,64), jobs.into_iter(), 192 * 1024 * 1024), Some(0b1100));
        assert_eq!(hd_optical_fences((0,64), jobs.into_iter(), 192 * 1024 * 1024), None);
        assert_eq!(hd_optical_fences((64,64), [65].into_iter(), 192 * 1024 * 1024), None);
        assert_eq!(hd_optical_fences((64,64), [3;6].into_iter(), 192 * 1024 * 1024), None);
        for rows in 1..=64 {
            let mask = hd_optical_fences((64,rows), jobs.into_iter(), 192 * 1024 * 1024).unwrap();
            let mut samples = 10;
            for (index,taps) in jobs.into_iter().enumerate() {
                samples += 2*(taps+1)+3;
                assert!(samples * 1024 * u64::from(rows) * 16 <= 192 * 1024 * 1024);
                if mask & (1<<index) != 0 { samples = 10; }
            }
            assert_eq!(mask & (1<<4), 0);
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    fn original_region_keeps_long_bounces_and_physical_kernels_separate() {
        let mut p = glare_fence_fixture(&[0.;3],1,1);
        let h = p.halation.as_mut().unwrap();
        h.scatter_core_px = 2.2 * 8192. / 35000.;
        h.scatter_tail_px = 9.7 * 8192. / 35000.;
        h.halation_first_sigma_px = 65. * 8192. / 35000.;
        assert_eq!(original_scatter_group(h), 3);
        h.halation_first_sigma_px = 24.;
        assert_eq!(original_scatter_group(h), 2);
        h.scatter_amount = 0.;
        assert_eq!(original_scatter_group(h), 1);
        h.scatter_amount = 0.5;
        h.scatter_tail_px = 8.01;
        assert_eq!(original_scatter_group(h), 1);
        h.scatter_tail_px = 1.;
        h.back_reflection = Some([crate::HalationComponentGpu {
            sigma_px: [0.5; 3], weight: [0.25; 3],
        }; 4]);
        assert_eq!(original_scatter_group(h), 1);
    }

    #[test]
    fn original_point_span_covers_odd_edges_and_falls_back_without_savings() {
        for [w,h] in [[241,213],[1024,1024],[1027,1137]] {
            for alignment in [1,4,16,32,64,128,256,512,1024] {
                for [x,y,cw,ch] in [[0,0,17,19],[w-31,h-37,31,37],[39,41,w-77,h-83]] {
                    let span = OriginalPointSpan::plan([w,h],[x,y,cw,ch],alignment).unwrap();
                    assert_eq!((span.first*12)%alignment,0);
                    assert!(span.first+span.count <= w*h);
                    assert!(y*w+x >= span.first && y*w+x-span.first < (alignment/4).max(1));
                    assert_eq!(span.first+span.count,(y+ch-1)*w+x+cw);
                    assert!(span.count.div_ceil(256)<(w*h).div_ceil(256));
                }
            }
        }
        for rect in [[0,0,1024,1024],[1,1,1024,1024],[16,16,0,1],[1,1,2,0],
            [u32::MAX,0,1,1],[0,u32::MAX,1,1]] {
            assert!(OriginalPointSpan::plan([1024,1024],rect,256).is_none());
        }
        assert!(OriginalPointSpan::plan([1024,1024],[1,1,2,3],24).is_none());
        assert!(OriginalPointSpan::plan([13,17],[1,1,2,3],256).is_none());
        let sample = OriginalPointSpan::plan([1024,1024],[91,91,842,842],256).unwrap();
        assert!(sample.count < 843*1024);
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    fn original_cpu_gamut_preserves_compact_core_and_patch_eligibility() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (w, h, x, y, fw, fh) = (173, 151, 13, 29, 8192, 6144);
        let rect = [x, y, w, h];
        let input: Vec<_> = (0..w*h*3).map(|i| 0.01 + (i*97%211) as f32 / 154.).collect();
        let checked = crate::ExportInput::from(input.clone());
        let mut p = glare_fence_fixture(&input, w, h);
        p.camera_lens_blur_px = None;
        p.multiscale_origin = Some([x, y]);
        p.defer_gamut_to_cpu = true;
        p.halation.as_mut().unwrap().export_optics = true;
        p.halation.as_mut().unwrap().halation_first_sigma_px = 15.2;
        p.print_grid = Some(crate::SpectralGrid { size: 9, low: [0.; 3], high: [2.; 3] });
        p.scan_grid = p.print_grid;
        let grain = p.grain.as_mut().unwrap();
        grain.pixel_offset = y * fw + x;
        grain.full_width = fw;
        for start in [crate::ChainStart::Rgb, crate::ChainStart::FilmLog] {
            p.start_at = start;
            let reference = gpu.run_film_chain_controlled(&p, &mut || true).unwrap();
            for ([l,t,cw,ch], proof) in [([0,0,35,25], false), ([72,56,29,39], true), ([144,132,29,19], false)] {
                let mut dst = vec![f32::NAN; (cw * ch * 3) as usize];
                let mut out = crate::PreviewOutput::for_checked_region(&checked, [fw,fh],
                    rect, [x+l,y+t,cw,ch], &mut dst, proof, false).unwrap();
                out.finish_at_display();
                let mut work = p.clone();
                work.image = crate::ChainImage::Preview(out.input());
                gpu.try_preview_into(&work, &mut out, &mut || true).unwrap();
                assert!(out.supports_original_patch());
                for row in 0..ch {
                    let slot = (((row+t)*w+l)*3) as usize;
                    let first = (row*cw*3) as usize;
                    assert!(dst[first..first+(cw*3) as usize].iter()
                        .zip(&reference.data[slot..]).all(|(a,b)| a.to_bits() == (*b as f32).to_bits()));
                }
            }
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    fn original_region_compacts_only_the_bounded_grain_finish() {
        let (w,h) = (1024,1024);
        let data = vec![0.; (w*h*3) as usize];
        let mut pixels = vec![0.; 328*328*3];
        let tile = crate::PreviewOutput::for_region(&data, [8192,6144],
            [2041,1573,w,h], [2389,1921,328,328], &mut pixels).unwrap();
        let mut p = glare_fence_fixture(&data,w,h);
        p.image = crate::ChainImage::Preview(tile.input());
        p.multiscale_origin = Some([2041,1573]);
        p.defer_gamut_to_cpu = false;
        let scratch = preview_tiles::Tile::default();
        let window = FinishRegion::for_preview(&p, &tile, &scratch).unwrap();
        assert_eq!(window.window, [344,344,336,336]);
        assert_eq!(window.core, [4,4,328,328]);
        p.halation.as_mut().unwrap().halation_first_sigma_px = 65. * 8192. / 35000.;
        p.dir_couplers.as_mut().unwrap().diffusion_tail_px = 200. * 8192. / 35000.;
        assert_eq!(OriginalBounceGrid::window(&p, window), Some([91,91,842,842]));
        let grid = OriginalBounceGrid::plan(&p, window).unwrap();
        assert_eq!(grid.origin_xy, 91 | (91 << 16));
        assert_eq!(grid.horizontal, [(53,59), (53,62), (53,63), (0,0)]);
        assert_eq!(grid.vertical, (53,53));
        p.halation.as_mut().unwrap().halation_n_bounces = 5;
        assert!(OriginalBounceGrid::plan(&p, window).is_none());
        p.halation.as_mut().unwrap().halation_n_bounces = 3;
        p.halation.as_mut().unwrap().scatter_amount = 0.;
        assert!(OriginalBounceGrid::plan(&p, window).is_none());
        p.halation.as_mut().unwrap().scatter_amount = 0.25;
        p.halation.as_mut().unwrap().back_reflection = Some([crate::HalationComponentGpu {
            sigma_px: [0.5; 3], weight: [0.25; 3],
        }; 4]);
        assert!(OriginalBounceGrid::plan(&p, window).is_none());
        assert!(FinishRegion::plan(&p, [348,348,328,328]).is_none());
        p.grain.as_mut().unwrap().microstructure = Some([0.1,1.]);
        assert!(FinishRegion::for_preview(&p, &tile, &scratch).is_none());
        p.grain = None;
        p.scanner_lens_blur_px = Some(1.);
        assert!(FinishRegion::for_preview(&p, &tile, &scratch).is_none());
        p.scanner_lens_blur_px = None;
        p.multiscale_origin = None;
        assert!(FinishRegion::for_preview(&p, &tile, &scratch).is_none());
    }

    #[test]
    fn original_dir_padding_covers_both_box_edges_for_every_phase() {
        for sigma in [0.01, 4.5, 11.99, 12., 23.99, 24., 32.5, 85., 129.9] {
            let d = crate::optical_blur_factor(sigma);
            let (radius, margin) = dir_fir_support(sigma, d);
            let support = radius * d + margin;
            assert!(support <= fir_blur_radius(sigma));
            if d == 1 { assert_eq!(support, radius); continue; }
            // Compute both expanded box endpoints independently, as in
            // optical_resample.wgsl, far from the clamped image boundaries.
            let mut max_distance = 0;
            for phase in 0..d {
                let x = 512 + phase;
                let first = ((x as f32 + 0.5) / d as f32 - 0.5).floor() as u32;
                let left = (first - radius) * d;
                let right = (first + 2 + radius) * d - 1;
                max_distance = max_distance.max((x - left).max(right - x));
            }
            assert_eq!(support, max_distance);
        }
    }

    #[test]
    fn original_export_optics_keep_tent_and_bilinear_support_inside_fir() {
        for sigma in [0.6, 4.49, 4.5, 7.0, 11.99, 12., 15.2, 21.52, 26.36, 85., 130.] {
            let support = fir_blur_radius(sigma);
            let (d, radius, _) = export_gaussian(sigma, support);
            if d == 1 { assert_eq!(support, radius); continue; }
            // The leftmost and rightmost tent taps feeding the two cells
            // read by expansion, with one replicated guard on either side.
            let mut worst = 0;
            for phase in 0..d {
                let x = 512 + phase;
                let base = ((x as f32 + 0.5) / d as f32 - 0.5 + 1.).floor() as u32;
                let left = (base - radius - 1) * d - d / 2;
                let right = (base + radius) * d - d / 2 + 2 * d - 1;
                worst = worst.max((x - left).max(right - x));
            }
            assert_eq!(worst, radius * d + 2 * d - 1);
            assert!(worst <= support);
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_region_export_optics_match_packed_at_every_phase() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (fw, fh) = (237u32, 245u32);
        let sample = |x: u32, y: u32| [
            if x == 0 || x + 1 == fw { 7. } else { 0.02 },
            if y == 0 || y + 1 == fh { 5. } else { 0.03 },
            0.01 + ((x * 47 + y * 83) % 211) as f32 / 167.,
        ];
        let input: Vec<_> = (0..fh).flat_map(|y| (0..fw).flat_map(move |x| sample(x, y))).collect();
        // Repeated 4x, mixed 2x/4x and direct/2x reflection kernels.
        for (sigma, scatter, tail) in [(15.2, 1.2, 9.), (8.9, 4.9, 1.3), (4., 1.2, 5.4)] {
            let mut p = glare_fence_fixture(&input, fw, fh);
            p.camera_lens_blur_px = None;
            p.defer_gamut_to_cpu = false;
            p.multiscale_origin = Some([0, 0]);
            let hp = p.halation.as_mut().unwrap();
            hp.export_optics = true;
            hp.halation_first_sigma_px = sigma;
            hp.scatter_tail_px = scatter;
            p.dir_couplers.as_mut().unwrap().diffusion_tail_px = tail;
            let reference = gpu.run_film_chain_controlled(&p, &mut || true).unwrap();
            // Compare a non-compact region, then clipped edges with
            // different phases. Keep enough real source for every effect.
            let rects = [
                ([0, 0, fw, fh], [0, 0, fw, fh]),
                ([0, 0, fw-13, fh-11], [0, 0, 21, 19]),
                ([5, 7, fw-5, fh-7], [fw-21, fh-19, 21, 19]),
                ([6, 6, fw-6, fh-6], [fw-21, fh-19, 21, 19]),
                ([7, 5, fw-7, fh-5], [fw-21, fh-19, 21, 19]),
                ([8, 8, fw-8, fh-8], [fw-21, fh-19, 21, 19]),
            ];
            let scope = gpu.preview_tile_scope(rects.len(), 0, None);
            for (rect @ [x,y,w,h], core @ [l,t,cw,ch]) in rects {
                let data: Vec<_> = (y..y+h).flat_map(|j| (x..x+w).flat_map(move |i| sample(i, j))).collect();
                let mut out = vec![f32::NAN; (cw*ch*3) as usize];
                let mut target = crate::PreviewOutput::for_region(&data, [fw,fh], rect, core, &mut out).unwrap();
                let mut window = p.clone();
                window.image = crate::ChainImage::Preview(target.input());
                window.multiscale_origin = Some([x, y]);
                window.grain.as_mut().unwrap().pixel_offset = y*fw+x;
                gpu.try_preview_into(&window, &mut target, &mut || true).unwrap();
                for row in 0..ch {
                    let start = (row * cw * 3) as usize;
                    let offset = (((row+t)*fw+l)*3) as usize;
                    for (a,b) in out[start..start+(cw*3) as usize].iter().zip(&reference.data[offset..]) {
                        assert_eq!(a.to_bits(), (*b as f32).to_bits(),
                            "sigma={sigma} rect={rect:?} row={row}");
                    }
                }
            }
            assert!(scope.finish().is_none());
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_region_cropped_bounces_keep_every_dir_phase_and_edge() {
        original_cropped_vs_full(false);
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_point_span_matches_full_dir_on_odd_edges_and_four_phases() {
        original_cropped_vs_full(true);
    }

    #[cfg(not(feature = "resource-audit"))]
    fn original_cropped_vs_full(export_optics: bool) {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (fw,fh) = (8192,6144);
        let (w,h) = (241,213);
        let input: Vec<_> = (0..w*h*3).map(|i| if i%113 == 0 { 4. }
            else { 0.01 + (i*97%211) as f32/154. }).collect();
        for (phase,tail) in [(0,1.3), (1,5.4), (2,8.9), (3,9.0)] {
            let (x,y) = (2336+phase, 1824+3-phase);
            let mut p = glare_fence_fixture(&input, w, h);
            p.camera_lens_blur_px = None;
            p.defer_gamut_to_cpu = false;
            p.multiscale_origin = Some([x,y]);
            let halation = p.halation.as_mut().unwrap();
            halation.export_optics = export_optics;
            halation.halation_first_sigma_px = 15.2;
            halation.halation_n_bounces = phase + 1;
            p.dir_couplers.as_mut().unwrap().diffusion_tail_px = tail;
            let grain = p.grain.as_mut().unwrap();
            grain.pixel_offset = y*fw+x;
            grain.full_width = fw;
            let baseline = gpu.run_film_chain_controlled(&p, &mut || true).unwrap();
            let scope = gpu.preview_tile_scope(3, 0, None);
            for [l,t,cw,ch] in [[0,0,35,25], [113,97,17,13], [212,193,29,20]] {
                let mut values = vec![f32::NAN; (cw*ch*3) as usize];
                let mut target = crate::PreviewOutput::for_region(&input, [fw,fh],
                    [x,y,w,h], [x+l,y+t,cw,ch], &mut values).unwrap();
                let mut work = p.clone();
                work.image = crate::ChainImage::Preview(target.input());
                let window = FinishRegion::for_preview(&work, &target,
                    &preview_tiles::Tile::default()).unwrap();
                if export_optics {
                    let support = OriginalBounceGrid::window(&work, window).unwrap();
                    let span = OriginalPointSpan::plan([w,h],support,
                        gpu.device.limits().min_storage_buffer_offset_alignment).unwrap();
                    assert!(span.count < w*h);
                } else {
                    let grid = OriginalBounceGrid::plan(&work, window).unwrap();
                    assert!(grid.vertical.0 * grid.vertical.1 < w.div_ceil(16) * h.div_ceil(16));
                }
                gpu.try_preview_into(&work, &mut target, &mut || true).unwrap();
                for row in 0..ch {
                    let offset = (((t + row) * w + l) * 3) as usize;
                    let start = (row * cw * 3) as usize;
                    for (a,b) in values[start..start+(cw*3) as usize].iter().zip(&baseline.data[offset..]) {
                        assert_eq!(a.to_bits(), (*b as f32).to_bits(),
                            "phase={phase} tail={tail} origin=({l},{t}) row={row}");
                    }
                }
            }
            assert!(scope.finish().is_none());
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_region_keeps_absolute_grain_and_drains_before_reentry() {
        use ResidentStage::{CameraOptics, Halation, FilmDensity, Dir, Output};
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (fw,fh) = (131,89);
        let (x,y,w,h) = (19,11,83,59);
        let rect = [x,y,w,h];
        let core = [x+5,y+7,65,41];
        let input: Vec<f32> = (0..w*h*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let field: Vec<f32> = (0..66*45*3).map(|i| (i%37) as f32/27.).collect();
        let checked = crate::PreviewCameraField::new(&field).unwrap();
        let mut p = glare_fence_fixture(&input, w, h);
        p.camera_lens_blur_px = None;
        p.defer_gamut_to_cpu = false;
        p.multiscale_origin = Some([x,y]);
        p.halation.as_mut().unwrap().scatter_tail_px = 0.5;
        let grain = p.grain.as_mut().unwrap();
        grain.pixel_offset = y*fw+x;
        grain.full_width = fw;
        p.diffusion_scattered = Some(crate::DiffusionScatteredGpu {
            field: &field, crop: [0,0,66,45], small_w: 66, small_h: 45,
            band_x0: x, band_y0: y, d: 2, p_s: 0.25,
        });
        p.print_grid = Some(crate::SpectralGrid { size: 17, low: [0.; 3], high: [2.; 3] });
        p.scan_grid = p.print_grid;
        for (edge, aligned, expected) in [
            (0, false, 4), (4096, false, 7), (8192, false, 7),
            (4096, true, 4), (8192, true, 4),
        ] {
            p.halation.as_mut().unwrap().export_optics = aligned;
            if edge != 0 {
                let scale = edge as f32 / 35000.;
                let h = p.halation.as_mut().unwrap();
                h.scatter_core_px = 2.2 * scale;
                h.scatter_tail_px = 9.7 * scale;
                h.halation_first_sigma_px = 65. * scale;
                let d = p.dir_couplers.as_mut().unwrap();
                d.diffusion_size_px = 20. * scale;
                d.diffusion_tail_px = 200. * scale;
            }
            let before = gpu.thread_submits();
            let baseline = gpu.run_film_chain_controlled(&p, &mut || true).unwrap();
            let reference = gpu.thread_submits() - before;
            for stop in [Some(CameraOptics), Some(Halation), Some(FilmDensity), Some(Dir), Some(Output), None] {
                if expected == 4 && stop == Some(Halation) { continue; }
                let mut out = vec![f32::NAN; (core[2]*core[3]*3) as usize];
                let mut tile = crate::PreviewOutput::for_region(&input, [fw,fh], rect, core, &mut out).unwrap();
                tile.set_camera_field(checked);
                let mut window = p.clone();
                window.image = crate::ChainImage::Preview(tile.input());
                let compact = FinishRegion::for_preview(&window, &tile, &preview_tiles::Tile::default()).unwrap();
                assert_eq!(compact.window, [1,3,73,49]);
                let scope = gpu.preview_tile_scope(1, 0, None);
                let before = gpu.thread_submits();
                let mut cancelled = false;
                let result = gpu.try_preview_into(&window, &mut tile, &mut || {
                    assert!(gpu.execution.try_lock().is_ok());
                    cancelled = gpu.thread_resident_progress().is_some_and(|s| Some(s.stage)==stop);
                    !cancelled
                });
                assert!(scope.finish().is_none());
                assert!(gpu.is_healthy() && !gpu.completion_uncertain());
                if stop.is_some() {
                    assert!(cancelled && result.is_none());
                    assert!(!tile.supports_original_patch());
                    continue;
                }
                result.unwrap();
                assert_eq!(tile.supports_original_patch(), aligned);
                let submits = gpu.thread_submits() - before;
                assert_eq!(submits, expected);
                assert!(submits < reference);
                for row in 0..core[3] {
                    let offset = (((core[1]-y+row)*w+core[0]-x)*3) as usize;
                    let start = (row*core[2]*3) as usize;
                    assert!(out[start..start+(core[2]*3) as usize].iter()
                        .zip(&baseline.data[offset..]).all(|(a,b)| a.to_bits()==(*b as f32).to_bits()));
                }
                eprintln!("original ROI optical edge={edge} aligned={aligned} submits {reference} -> {submits}, core matches packed input");
            }
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_patch_rechecks_admission_and_drains_before_camera_mix() {
        use ResidentStage::{Front, CameraOptics, FilmDensity, Dir, Output};
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (fw, fh) = (1392, 1112);
        let (x, y, w, h) = (47, 29, 1280, 1024);
        let core = [x + 381, y + 253, 514, 514];
        let pixels = (w * h) as usize;
        assert_eq!(pixels as u64, crate::ORIGINAL_PATCH_PIXELS);
        let input: Vec<f32> = (0..pixels*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let field: Vec<f32> = (0..174*139*3).map(|i| (i%37) as f32/27.).collect();
        let mut p = glare_fence_fixture(&input, w, h);
        p.camera_lens_blur_px = None;
        p.defer_gamut_to_cpu = false;
        p.multiscale_origin = Some([x, y]);
        let hp = p.halation.as_mut().unwrap();
        hp.export_optics = true;
        hp.scatter_tail_px = 2.3;
        hp.halation_first_sigma_px = 15.2;
        let dir = p.dir_couplers.as_mut().unwrap();
        dir.diffusion_size_px = 4.7;
        dir.diffusion_tail_px = 46.8;
        let grain = p.grain.as_mut().unwrap();
        grain.pixel_offset = y * fw + x;
        grain.full_width = fw;
        p.diffusion_scattered = Some(crate::DiffusionScatteredGpu {
            field: &field, crop: [0, 0, 174, 139], small_w: 174, small_h: 139,
            band_x0: x, band_y0: y, d: 8, p_s: 0.25,
        });
        p.print_grid = Some(crate::SpectralGrid { size: 17, low: [0.; 3], high: [2.; 3] });
        p.scan_grid = p.print_grid;
        let baseline = gpu.run_film_chain_controlled(&p, &mut || true).unwrap();
        let mut out = vec![f32::NAN; (core[2] * core[3] * 3) as usize];
        let mut tile = crate::PreviewOutput::for_original_patch(&input, [fw, fh],
            [x, y, w, h], core, &mut out).unwrap();
        p.image = crate::ChainImage::Preview(tile.input());
        for i in 0..5 {
            let mut invalid = p.clone();
            match i {
                0 => invalid.halation.as_mut().unwrap().export_optics = false,
                1 => invalid.stage_batched = false,
                2 => invalid.grain.as_mut().unwrap().grain_blur = 32.1,
                3 => invalid.scanner_lens_blur_px = Some(0.1),
                _ => invalid.multiscale_origin = None,
            }
            let before = gpu.thread_submits();
            assert!(gpu.try_preview_into(&invalid, &mut tile, &mut || true).is_none());
            assert!(!tile.supports_original_patch());
            assert_eq!(gpu.thread_submits(), before);
        }
        for (stop, submits) in [
            (Some(Front), 1), (Some(CameraOptics), 2), (Some(FilmDensity), 3),
            (Some(Dir), 4), (Some(Output), 5), (None, 5),
        ] {
            let scope = gpu.original_tile_scope(1, pixels, None);
            let before = gpu.thread_submits();
            let result = gpu.try_preview_into(&p, &mut tile, &mut || {
                assert!(gpu.execution.try_lock().is_ok());
                !gpu.thread_resident_progress().is_some_and(|s| Some(s.stage) == stop)
            });
            assert_eq!(gpu.thread_submits() - before, submits);
            assert_eq!(result.is_some(), stop.is_none());
            assert_eq!(tile.supports_original_patch(), stop.is_none());
            assert_eq!(gpu.finish_original_tiles(scope, pixels).is_some(), stop.is_none());
            assert!(gpu.is_healthy() && !gpu.completion_uncertain());
        }
        for row in 0..core[3] {
            let offset = (((core[1] - y + row) * w + core[0] - x) * 3) as usize;
            let start = (row * core[2] * 3) as usize;
            assert!(out[start..start + (core[2] * 3) as usize].iter()
                .zip(&baseline.data[offset..]).all(|(a,b)| a.to_bits() == (*b as f32).to_bits()));
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_sized_preview_joins_bounded_work_and_cancels_unlocked() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (w, h) = (83, 59);
        let rect = [0, 0, w, h];
        let input: Vec<f32> = (0..w*h*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let source = crate::PreviewSource::new(&input, w, h).unwrap();
        let mut dst = vec![0.; input.len()];
        let grid = crate::SpectralGrid { size: 17, low: [0.; 3], high: [2.; 3] };
        let mut p = glare_fence_fixture(&input, w, h);
        p.camera_lens_blur_px = None;
        p.defer_gamut_to_cpu = false;
        p.multiscale_origin = Some([0, 0]);
        p.halation.as_mut().unwrap().scatter_tail_px = 0.5;
        p.print_grid = Some(grid);
        p.scan_grid = Some(grid);
        let expected = gpu.try_preview_rgb(&p, &mut || true).unwrap();
        let bytes = u64::from(w*h)*12;
        for cancel in [true, false] {
            let scope = gpu.preview_tile_scope_sized(1, bytes, None, (w*h) as usize);
            let mut tile = source.tile(rect, rect, &mut dst).unwrap();
            let mut strided = p.clone();
            strided.image = crate::ChainImage::Preview(tile.input());
            let before = gpu.thread_submits();
            let mut checks = 0;
            let result = gpu.try_preview_into(&strided, &mut tile, &mut || {
                assert!(gpu.execution.try_lock().is_ok());
                checks += 1;
                !cancel || checks != 2
            });
            assert!(checks >= 2 && gpu.is_healthy());
            assert_eq!(result.is_none(), cancel);
            assert_eq!(scope.finish().is_none(), cancel);
            if cancel { continue; }
            if gpu.mappable_primary_buffers() { assert_eq!(gpu.thread_submits() - before, 1); }
            assert!(dst.iter().zip(&expected.data).all(|(a,b)| a.to_bits() == b.to_bits()));
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_preview_four_submits_match_packed_mist_and_restore_fallback_fences() {
        use ResidentStage::{CameraOptics, FilmDensity, Dir, Grain, Print, Output};
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (w, h) = (83, 59);
        let rect = [0, 0, w, h];
        let input: Vec<f32> = (0..w*h*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let source = crate::PreviewSource::new(&input, w, h).unwrap();
        let mut dst = vec![0.; input.len()];
        let field: Vec<f32> = (0..42*30*3).map(|i| (i%37) as f32/27.).collect();
        let bytes = u64::from(w*h)*12;
        let grid = crate::SpectralGrid { size: 17, low: [0.; 3], high: [2.; 3] };
        let invalid = crate::SpectralGrid { size: 129, ..grid };
        for (direct, print, scan, fallback) in [
            (false, grid, grid, None), (true, grid, grid, None),
            (false, invalid, grid, Some(Grain)), (false, grid, invalid, Some(Print)),
            (true, grid, invalid, Some(Grain)),
        ] {
            let mut p = glare_fence_fixture(&input, w, h);
            p.camera_lens_blur_px = None;
            p.defer_gamut_to_cpu = false;
            p.multiscale_origin = Some([0, 0]);
            p.halation.as_mut().unwrap().scatter_tail_px = 0.5;
            p.diffusion_scattered = Some(crate::DiffusionScatteredGpu {
                field: &field, crop: [0, 0, 42, 30], small_w: 42, small_h: 30,
                band_x0: 0, band_y0: 0, d: 2, p_s: 0.25,
            });
            p.scan_film = direct;
            p.print_grid = (!direct).then_some(print);
            p.scan_grid = Some(scan);
            let before = gpu.thread_submits();
            let expected = gpu.try_preview_rgb(&p, &mut || true).unwrap();
            if fallback.is_none() { assert_eq!(gpu.thread_submits() - before, 6); }
            // A tap in an uncommitted or cancelled tile can never be replayed.
            for stop in [CameraOptics, FilmDensity, Dir, Output].into_iter().chain(fallback) {
                let mut tile = source.tile(rect, rect, &mut dst).unwrap();
                let mut strided = p.clone();
                strided.image = crate::ChainImage::Preview(tile.input());
                let scope = gpu.preview_tile_scope(1, bytes, None);
                let mut cancelled = false;
                assert!(gpu.try_preview_into(&strided, &mut tile, &mut || {
                    assert!(gpu.execution.try_lock().is_ok());
                    cancelled = gpu.thread_resident_progress().is_some_and(|s| s.stage == stop);
                    !cancelled
                }).is_none());
                assert!(cancelled && scope.finish().is_none());
                assert!(gpu.is_healthy() && !gpu.completion_uncertain());
            }
            let mut old = None;
            for replay in [false, true] {
                dst.fill(f32::NAN);
                let mut tile = source.tile(rect, rect, &mut dst).unwrap();
                let mut strided = p.clone();
                strided.image = crate::ChainImage::Preview(tile.input());
                let scope = gpu.preview_tile_scope(1, bytes, old.take());
                assert_eq!(scope.replaying(), replay);
                let before = gpu.thread_submits();
                gpu.try_preview_into(&strided, &mut tile, &mut || true).unwrap();
                if fallback.is_none() {
                    assert_eq!(gpu.thread_submits() - before, if replay { 1 } else { 4 });
                }
                old = scope.finish();
                assert!(old.is_some());
                assert!(dst.iter().zip(&expected.data).all(|(a,b)| a.to_bits() == b.to_bits()));
            }
        }
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_bounded_preview_batches_match_every_bit_and_cancel_at_dir() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (w, h) = (103, 61);
        let input: Vec<f32> = (0..w*h*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let mut p = glare_fence_fixture(&input, w, h);
        p.defer_gamut_to_cpu = false;
        p.camera_lens_blur_px = None;
        p.multiscale_origin = Some([0, 0]);
        let grid = crate::SpectralGrid {size: 17, low:[0.;3], high:[2.;3]};
        p.print_grid = Some(grid);
        p.scan_grid = Some(grid);
        assert!(preview_tiles::Batches::for_tile(&p, w*h).tail);
        let before = gpu.thread_submits();
        let expected = gpu.run_film_chain_controlled(&p, &mut || true).unwrap();
        let reference = gpu.thread_submits() - before;
        assert!(gpu.try_preview_rgb(&p, &mut || {
            assert!(gpu.execution.try_lock().is_ok());
            !gpu.thread_resident_progress().is_some_and(|s| s.stage == ResidentStage::Dir)
        }).is_none());
        assert!(gpu.is_healthy() && !gpu.completion_uncertain());
        let before = gpu.thread_submits();
        let rgb = gpu.try_preview_rgb(&p, &mut || {
            assert!(gpu.execution.try_lock().is_ok());
            true
        }).unwrap();
        assert!(gpu.thread_submits() - before < reference);
        assert_eq!(rgb.data.len(), expected.data.len());
        assert!(rgb.data.iter().zip(&expected.data).all(|(a,b)| a.to_bits()==(*b as f32).to_bits()));
        // The optional scan grid can fail validation after a valid print LUT.
        // A cancellation at this restored boundary cannot run spectral scan.
        p.scan_grid = Some(crate::SpectralGrid { size: 129, ..grid });
        assert!(gpu.try_preview_rgb(&p, &mut || {
            assert!(gpu.execution.try_lock().is_ok());
            !gpu.thread_resident_progress().is_some_and(|s| s.stage == ResidentStage::Print)
        }).is_none());
        assert!(gpu.is_healthy() && !gpu.completion_uncertain());
    }

    #[test]
    #[cfg(not(feature = "resource-audit"))]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_preview_camera_mix_and_direct_scan_match_separate_fences() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (w, h) = (73, 55);
        let input: Vec<f32> = (0..w*h*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        // The tile borrows an offset crop of the full scatter field.
        let field: Vec<f32> = (0..41*33*3).map(|i| (i%37) as f32/27.).collect();
        let mut p = glare_fence_fixture(&input, w, h);
        p.defer_gamut_to_cpu = false;
        p.camera_lens_blur_px = None;
        p.multiscale_origin = Some([3, 5]);
        p.diffusion_scattered = Some(crate::DiffusionScatteredGpu {
            field: &field, crop: [0, 0, 41, 33], small_w: 41, small_h: 33,
            band_x0: 3, band_y0: 5, d: 2, p_s: 0.25,
        });
        let grid = crate::SpectralGrid { size: 17, low: [0.; 3], high: [2.; 3] };
        p.scan_film = true;
        p.scan_grid = Some(grid);
        let bytes = u64::from(w*h)*12;
        let scope = gpu.preview_tile_scope(1, bytes, None);
        let before = gpu.thread_submits();
        assert!(gpu.try_preview_rgb(&p, &mut || {
            assert!(gpu.execution.try_lock().is_ok());
            !gpu.thread_resident_progress().is_some_and(|s| s.stage == ResidentStage::CameraOptics)
        }).is_none());
        assert_eq!(gpu.thread_submits() - before, 1);
        assert!(scope.finish().is_none());
        assert!(gpu.is_healthy() && !gpu.completion_uncertain());

        for (direct, valid_grid) in [(true, true), (true, false), (false, true)] {
            p.scan_film = direct;
            p.print_grid = (!direct).then_some(grid);
            p.scan_grid = Some(if valid_grid { grid } else { crate::SpectralGrid { size: 129, ..grid } });
            let expected = gpu.run_film_chain_controlled(&p, &mut || true).unwrap();
            let scope = gpu.preview_tile_scope(1, bytes, None);
            let before = gpu.thread_submits();
            let mut stages = Vec::new();
            let rgb = gpu.try_preview_rgb(&p, &mut || {
                assert!(gpu.execution.try_lock().is_ok());
                if let Some(progress) = gpu.thread_resident_progress() { stages.push(progress.stage); }
                true
            }).unwrap();
            assert!(scope.finish().is_some());
            assert_eq!(gpu.thread_submits() - before, if valid_grid { 6 } else { 7 });
            assert_eq!(stages.first(), Some(&ResidentStage::CameraOptics));
            assert!(!stages.contains(&ResidentStage::Print));
            assert_eq!(stages.contains(&ResidentStage::Scan), !valid_grid);
            assert_eq!(rgb.data.len(), expected.data.len());
            assert!(rgb.data.iter().zip(&expected.data).all(|(a,b)| a.to_bits()==(*b as f32).to_bits()));
        }
    }

    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_empty_preview_camera_keeps_pixels_and_cancellation() {
        let gpu = WgpuBackend::new().expect("Vulkan required");
        let (w, h) = (19, 13);
        let input: Vec<f32> = (0..w*h*3).map(|i| 0.01 + (i%127) as f32/91.).collect();
        let mut p = glare_fence_fixture(&input, w, h);
        assert!(gpu.try_preview_rgb(&p, &mut || true).is_none());
        p.defer_gamut_to_cpu = false;
        for lens in [None, Some(0.6)] {
            p.camera_lens_blur_px = lens;
            let before = gpu.thread_submits();
            let mut checkpoints = 0;
            let expected = gpu.run_film_chain_controlled(&p, &mut || {
                assert!(gpu.execution.try_lock().is_ok());
                checkpoints += 1;
                true
            }).unwrap();
            let old_count = gpu.thread_submits() - before;
            let before = gpu.thread_submits();
            let mut stages = Vec::new();
            let actual = gpu.try_preview_rgb(&p, &mut || {
                assert!(gpu.execution.try_lock().is_ok());
                stages.push(gpu.thread_resident_progress().map(|s| s.stage));
                true
            }).unwrap();
            assert_eq!(gpu.thread_submits() - before, old_count - u64::from(lens.is_none()));
            assert_eq!(stages.len(), checkpoints);
            assert_eq!(stages.contains(&Some(ResidentStage::CameraOptics)), lens.is_some());
            assert_eq!((actual.width, actual.height), (w, h));
            assert_eq!(actual.data.len(), expected.data.len());
            for (a, b) in actual.data.iter().zip(&expected.data) {
                assert_eq!(a.to_bits(), (*b as f32).to_bits());
            }
            if lens.is_some() { continue; }
            let before = gpu.thread_submits();
            let mut fronts = 0;
            let cancelled = gpu.try_preview_rgb(&p, &mut || {
                assert!(gpu.execution.try_lock().is_ok());
                if gpu.thread_resident_progress().is_some_and(|s| s.stage == ResidentStage::Front) {
                    fronts += 1;
                }
                fronts < 2
            });
            assert!(cancelled.is_none());
            assert_eq!(fronts, 2);
            assert_eq!(gpu.thread_submits() - before, 1);
            assert!(gpu.is_healthy() && !gpu.completion_uncertain());
            assert!(gpu.execution.try_lock().is_ok());
        }
    }

    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_empty_glare_fence_21_to_20_preserves_pixels_and_safe_checkpoints() {
        let gpu=WgpuBackend::new().expect("real GPU required, no CPU fallback or silent skip");
        let (w,h)=(19,13);let input:Vec<f32>=(0..w*h*3).map(|i|0.01+(i%127) as f32/91.).collect();
        // Explicit stage batching on a tiny fixture tests the actual schedule cheaply.
        let mut p=glare_fence_fixture(&input,w,h);
        let before=gpu.thread_submits();let mut old_checkpoints=0;
        let expected=gpu.run_film_chain_capture_controlled_impl::<true>(&p,None,None,None,&mut || {
            assert!(gpu.execution.try_lock().is_ok(),"checkpoint must be outside device lock");
            old_checkpoints+=1;true
        }).unwrap();
        assert_eq!(gpu.thread_submits()-before,21);
        assert_eq!(gpu.thread_resident_progress().unwrap().completed_batches,21);
        let before=gpu.thread_submits();let mut stages=Vec::new();
        let actual=gpu.run_film_chain_capture_controlled(&p,None,&mut || {
            assert!(gpu.execution.try_lock().is_ok());
            stages.push(gpu.thread_resident_progress().map(|v|v.stage));true
        }).unwrap();
        assert_eq!(gpu.thread_submits()-before,20);
        assert_eq!(actual.data,expected.data);assert!(actual.data.iter().all(|v|v.is_finite()));
        assert_eq!(stages.len(),old_checkpoints,"empty fence removal must keep cancellation opportunities");
        assert!(!stages.contains(&Some(ResidentStage::Glare)),"no fictitious completed GPU stage");
        assert_eq!(stages.iter().filter(|s|**s==Some(ResidentStage::Scan)).count(),2);
        let progress=gpu.thread_resident_progress().unwrap();
        assert_eq!((progress.stage,progress.completed_batches),(ResidentStage::Output,20));

        // Cancellation at the preserved empty-stage checkpoint must stop before final readback.
        let before=gpu.thread_submits();let mut scans=0;
        let cancelled=gpu.run_film_chain_capture_controlled(&p,None,&mut || {
            assert!(gpu.execution.try_lock().is_ok());
            if gpu.thread_resident_progress().is_some_and(|v|v.stage==ResidentStage::Scan) {scans+=1;}
            scans<2
        });
        assert!(cancelled.is_none());assert_eq!(gpu.thread_submits()-before,19);
        assert!(gpu.is_healthy());assert!(!gpu.completion_uncertain());assert!(gpu.execution.try_lock().is_ok());
        assert_eq!(gpu.run_film_chain_capture_controlled(&p,None,&mut ||true).unwrap().data,expected.data);
        let before=gpu.thread_submits();
        assert!(gpu.run_film_chain_capture_controlled(&p,None,&mut ||false).is_none());
        assert_eq!(gpu.thread_submits(),before);

        // A real glare dispatch still needs its completion fence and is unchanged.
        p.glare=Some(crate::GlareGpuParams{mu:-3.,sigma:0.2,blur_px:0.6,base_seed:19,
            rgb_offset:[0.02,0.03,0.01],pixel_offset:0,full_width:w});
        let before=gpu.thread_submits();
        let expected_glare=gpu.run_film_chain_capture_controlled_impl::<true>(&p,None,None,None,&mut ||true).unwrap();
        assert_eq!(gpu.thread_submits()-before,21);
        let before=gpu.thread_submits();
        assert_eq!(gpu.run_film_chain_capture_controlled(&p,None,&mut ||true).unwrap().data,expected_glare.data);
        assert_eq!(gpu.thread_submits()-before,21);
        // Small, unbatched preview retains its existing single-submit path too.
        p.stage_batched=false;p.glare=None;
        let before=gpu.thread_submits();
        let unbatched=gpu.run_film_chain_capture_controlled(&p,None,&mut ||true).unwrap();
        assert_eq!(gpu.thread_submits()-before,1);assert_eq!(unbatched.data,expected.data);
    }

    #[test]
    fn unconfirmed_submission_retires_on_every_unwind_boundary() {
        use std::sync::atomic::{AtomicBool, Ordering};
        for boundary in ["queue.submit", "map_async", "device.poll", "map error", "map timeout"] {
            let healthy=AtomicBool::new(true);
            let uncertain=AtomicBool::new(false);
            let result=std::panic::catch_unwind(|| {
                // Same guard is installed before the actual queue call.
                let _pending=SubmittedWork { in_flight: None, healthy: &healthy, completion_uncertain: &uncertain, completed: false, #[cfg(feature = "resource-audit")] owner: None, #[cfg(feature = "resource-audit")] pending_writes: None };
                panic!("simulated {boundary}");
            });
            assert!(result.is_err());
            assert!(uncertain.load(Ordering::Acquire), "{boundary}");
            assert!(!healthy.load(Ordering::Acquire), "{boundary}");
        }
    }

    #[test]
    fn confirmed_maps_allow_cpu_failure_without_false_isolation() {
        use std::sync::atomic::{AtomicBool, Ordering};
        let healthy=AtomicBool::new(true);
        let uncertain=AtomicBool::new(false);
        let result=std::panic::catch_unwind(|| {
            let mut pending=SubmittedWork { in_flight: None, healthy: &healthy, completion_uncertain: &uncertain, completed: false, #[cfg(feature = "resource-audit")] owner: None, #[cfg(feature = "resource-audit")] pending_writes: None };
            // This transition occurs only after ALL mapping callbacks succeed.
            pending.completed=true;
            panic!("simulated later readback or CPU conversion failure");
        });
        assert!(result.is_err());
        assert!(!uncertain.load(Ordering::Acquire));
        assert!(healthy.load(Ordering::Acquire));
    }

    #[test]
    fn pre_submit_failure_is_safe_and_uncertain_retirement_is_sticky() {
        use std::sync::atomic::{AtomicBool, Ordering};
        let healthy=AtomicBool::new(true);
        let uncertain=AtomicBool::new(false);
        let _=std::panic::catch_unwind(|| panic!("simulated allocation failure before submit guard"));
        assert!(!uncertain.load(Ordering::Acquire));
        assert!(healthy.load(Ordering::Acquire));
        drop(SubmittedWork { in_flight: None, healthy: &healthy, completion_uncertain: &uncertain, completed: false, #[cfg(feature = "resource-audit")] owner: None, #[cfg(feature = "resource-audit")] pending_writes: None });
        drop(SubmittedWork { in_flight: None, healthy: &healthy, completion_uncertain: &uncertain, completed: true, #[cfg(feature = "resource-audit")] owner: None, #[cfg(feature = "resource-audit")] pending_writes: None });
        assert!(uncertain.load(Ordering::Acquire));
        assert!(!healthy.load(Ordering::Acquire));
    }

    #[test]
    fn point_dispatch_respects_device_group_and_u32_limits() {
        let cap=65_535u32;
        let last=u64::from(cap)*u64::from(POINT_WORKGROUP_SIZE);
        assert_eq!(point_dispatch_groups(0,cap),None);
        assert_eq!(point_dispatch_groups(1,cap),Some(1));
        assert_eq!(point_dispatch_groups(256,cap),Some(1));
        assert_eq!(point_dispatch_groups(257,cap),Some(2));
        assert_eq!(point_dispatch_groups(last,cap),Some(cap));
        assert_eq!(point_dispatch_groups(last+1,cap),None);
        assert_eq!(point_dispatch_groups(1,0),None);
        assert_eq!(point_dispatch_groups(u64::from(u32::MAX)+1,u32::MAX),None);
        // Highlight boost launches one invocation per scalar, not per pixel.
        assert!(point_dispatch_groups((last/3)*3,cap).is_some());
        assert!(point_dispatch_groups((last/3+1)*3,cap).is_none());
    }

    #[test]
    fn mobile_256_and_512_limits_support_resident_kernels() {
        for maximum in [256,512,1024] {
            let mut limits=wgpu::Limits::default();
            limits.max_compute_invocations_per_workgroup=maximum;
            limits.max_compute_workgroup_size_x=maximum;
            assert!(supports_resident_workgroups(&limits));
        }
        let mut limits=wgpu::Limits::default();
        limits.max_compute_invocations_per_workgroup=128;
        assert!(!supports_resident_workgroups(&limits));
        limits.max_compute_invocations_per_workgroup=256;
        limits.max_compute_workgroup_size_x=128;
        assert!(!supports_resident_workgroups(&limits));
        limits.max_compute_workgroup_size_x=256;
        limits.max_compute_workgroup_size_y=8;
        assert!(!supports_resident_workgroups(&limits));
    }

    #[test]
    fn composed_dir_shader_validates_and_retains_both_entry_points() {
        for (source, entry_name) in [
            (super::DIR_FINISH_WGSL, "finish_dir"),
            (super::DIR_DENSITY_MATMUL_WGSL, "density_dir_matmul"),
            (super::density_raw_source(), "halo_density_dir"),
            (super::density_raw_source(), "raw_density_dir"),
            (super::density_raw_source(), "halo_density"),
            (super::density_raw_source(), "raw_density"),
            (super::FILM_DENSITY_PACK_WGSL, "density_curve_pack"),
        ] {
            let module = wgpu::naga::front::wgsl::parse_str(source)
                .unwrap_or_else(|e| panic!("{entry_name}: {}", e.emit_to_string(source)));
            wgpu::naga::valid::Validator::new(
                wgpu::naga::valid::ValidationFlags::all(),
                wgpu::naga::valid::Capabilities::all(),
            )
            .validate(&module)
            .unwrap_or_else(|e| panic!("{entry_name}: {}", e.emit_to_string(source)));
            assert!(
                module
                    .entry_points
                    .iter()
                    .any(|e| e.name == entry_name && e.workgroup_size == [super::POINT_WORKGROUP_SIZE, 1, 1]),
                "missing {entry_name}"
            );
            assert!(module.entry_points.iter().any(|e| e.name == "main"), "missing main in {entry_name}");
        }
    }

    #[test]
    fn vertical_fir_accumulation_matches_materialized_plane_bit_for_bit() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let (w, h) = (13u32, 15u32);
        let src: Vec<f32> = (0..w*h*3).map(|i| ((i * 29 % 937) as f32 - 500.) / 113.).collect();
        let mut acc = vec![0.25f32; src.len()];
        for (i, sigma) in [0.01f32, 1.25, 2.85, 3.80, 15.2, 111.0].into_iter().enumerate() {
            let radius = super::fir_blur_radius(sigma);
            let mut weights = super::physical_fir_kernel(sigma, radius).to_vec();
            let clear = u32::from(i == 0);
            let scale = 0.36f32 / (1.0 + i as f32);
            let run = |shader, data: &[f32], kernel: &[f32]| gpu.dispatch_compute(shader, &[
                super::GpuBuffer::uniform(bytemuck::cast_slice(&[w, h, radius, 0])),
                super::GpuBuffer::storage_ro(bytemuck::cast_slice(data)),
                super::GpuBuffer::storage_ro(bytemuck::cast_slice(kernel)),
                super::GpuBuffer::storage_rw(bytemuck::cast_slice(&acc)),
            ], 1, 3);
            let mid = run(super::ORIGINAL_FIR_H, &src, &weights);
            let vertical = run(super::ORIGINAL_FIR_V, &mid, &weights);
            let materialized = gpu.dispatch_compute(
                include_str!("../../spektrafilm-shaders/wgsl/add_scaled.wgsl"), &[
                    super::GpuBuffer::uniform(bytemuck::cast_slice(&[w*h, scale.to_bits(), clear, 0])),
                    super::GpuBuffer::storage_ro(bytemuck::cast_slice(&vertical)),
                    super::GpuBuffer::storage_rw(bytemuck::cast_slice(&acc)),
                ], w*h, 2);
            weights.extend_from_slice(&[scale, clear as f32]);
            let fused = run(super::ORIGINAL_FIR_ACCUMULATE, &mid, &weights);
            assert!(fused.iter().zip(&materialized).all(|(a,b)| a.to_bits() == b.to_bits()),
                "vertical FIR changed a bit at sigma {sigma}");
            acc = materialized;
        }
    }

    #[test]
    fn guarded_fir_rejects_short_bindings_and_overflow_before_first_access() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        for shader in [super::ORIGINAL_FIR_H, super::ORIGINAL_FIR_V, super::ORIGINAL_FIR_ACCUMULATE] {
            for (width, height, radius, src, dst, weights) in [
                (2u32, 2u32, 0u32, 11, 12, 3), (2, 2, 0, 12, 11, 3),
                (2, 2, 257, 12, 12, 517), (65536, 65536, 1, 12, 12, 5),
                (u32::MAX, 2, 1, 12, 12, 5), (2, 2, 2, 12, 12, 4),
                (2, 2, 1, 12, 12, if shader == super::ORIGINAL_FIR_ACCUMULATE {4} else {2}),
            ] {
                let output = gpu.dispatch_compute(shader, &[
                    super::GpuBuffer::uniform(bytemuck::cast_slice(&[width,height,radius,0])),
                    super::GpuBuffer::storage_ro(bytemuck::cast_slice(&vec![1.0f32;src])),
                    super::GpuBuffer::storage_ro(bytemuck::cast_slice(&vec![1.0f32;weights])),
                    super::GpuBuffer::storage_rw(bytemuck::cast_slice(&vec![2.0f32;dst])),
                ], 1, 3);
                assert_eq!(output, vec![2.0f32;dst]);
            }
        }
    }

    #[test]
    fn paired_fir_matches_64_lane_reference_across_odd_columns() {
        let Some(gpu) = WgpuBackend::new() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        for shader in [super::ORIGINAL_FIR_H, super::ORIGINAL_FIR_V, super::ORIGINAL_FIR_ACCUMULATE] {
            let old = shader.replace("WG_X = 8u", "WG_X = 4u").replace("WG_X = 32u", "WG_X = 16u");
            let old: &'static str = Box::leak(old.into_boxed_str());
            for (w, h, left, sigma) in [(1u32, 1u32, 0u32, 0.1f32), (31, 13, 2, 1.5),
                (32, 16, 0, 2.5), (65, 15, 3, 3.8), (131, 11, 1, 15.2)] {
                let radius = super::fir_blur_radius(sigma);
                let mut kernel = super::physical_fir_kernel(sigma, radius).to_vec();
                kernel.extend_from_slice(&[0.19, 0.]);
                let data: Vec<f32> = (0..w*h*3).map(|i| ((i * 23 % 331) as f32 - 100.) / 43.).collect();
                let run = |source, cols| gpu.dispatch_compute(source, &[
                    super::GpuBuffer::uniform(bytemuck::cast_slice(&[w, h, radius, left])),
                    super::GpuBuffer::storage_ro(bytemuck::cast_slice(&data)),
                    super::GpuBuffer::storage_ro(bytemuck::cast_slice(&kernel)),
                    super::GpuBuffer::storage_rw(bytemuck::cast_slice(&data)),
                ], w.div_ceil(cols) * super::POINT_WORKGROUP_SIZE, 3);
                let reference = run(old, 16);
                let paired = run(shader, 32);
                assert!(paired.iter().zip(&reference).all(|(a,b)| a.to_bits()==b.to_bits()));
            }
        }
    }

    #[test]
    fn original_fir_shaders_parse_and_validate() {
        for (label, source, expected_wg) in [
            ("ORIGINAL_FIR_H", super::ORIGINAL_FIR_H, [8, 16, 1]),
            ("ORIGINAL_FIR_V", super::ORIGINAL_FIR_V, [32, 4, 1]),
            ("ORIGINAL_FIR_ACCUMULATE", super::ORIGINAL_FIR_ACCUMULATE, [32, 4, 1]),
        ] {
            let module = wgpu::naga::front::wgsl::parse_str(source)
                .unwrap_or_else(|e| panic!("{label}: {}", e.emit_to_string(source)));
            wgpu::naga::valid::Validator::new(
                wgpu::naga::valid::ValidationFlags::all(),
                wgpu::naga::valid::Capabilities::all(),
            )
            .validate(&module)
            .unwrap_or_else(|e| panic!("{label}: {}", e.emit_to_string(source)));
            assert_eq!(module.entry_points.len(), 1, "{label}");
            assert_eq!(module.entry_points[0].workgroup_size, expected_wg, "{label}");
        }
    }

    #[test]
    fn point_shader_width_matches_dispatch_and_all_modules_validate() {
        let dir=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../spektrafilm-shaders/wgsl");
        let expected=format!("@workgroup_size({POINT_WORKGROUP_SIZE})");
        let (mut points,mut spatial,mut reductions,mut gathers)=(0,0,0,0);
        for path in std::fs::read_dir(dir).unwrap().map(|p|p.unwrap().path()) {
            if !path.extension().is_some_and(|e|e=="wgsl") {continue;}
            let source=std::fs::read_to_string(&path).unwrap();
            let name=path.file_name().unwrap().to_str().unwrap();
            if name=="max_reduce.wgsl" {
                assert!(source.contains("@workgroup_size(256)"));
                assert!(source.contains("wid.x * 2048u"));
                reductions+=1;
            } else if name=="preview_front_max.wgsl" {
                // One scalar result per workgroup. Each lane consumes
                // exactly eight strided samples, except at the clipped tail.
                assert_eq!(super::FRONT_MAXIMUM_SAMPLES, 2048);
                assert!(source.contains(&expected));
                assert!(source.contains("block.x * 2048u + lane"));
                assert!(source.contains("min(start + 2048u, len); i += 256u"));
                assert!(source.contains("scratch: array<u32, 256>"));
                assert!(source.contains("dst[block.x]"));
                reductions+=1;
            } else if name=="front_max_fused.wgsl" {
                assert!(source.contains(&expected));
                assert!(source.contains("block.x * 2048u"));
                assert!(source.contains("scratch: array<u32, 256>"));
                assert!(source.contains("workgroupBarrier()"));
                assert!(source.contains("dst[block.x]"));
                reductions+=1;
            } else if name=="film_density_gather.wgsl" {
                // Bounded thumbnail samples use their own 64-thread dispatcher.
                assert!(source.contains("@workgroup_size(64)"));
                assert!(source.contains("if i >= params.count { return; }"));
                gathers+=1;
            } else if source.contains("@workgroup_size(16, 16)") {spatial+=1;}
            else {assert!(source.contains(&expected),"{}",path.display());points+=1;}
            let module=wgpu::naga::front::wgsl::parse_str(&source).unwrap_or_else(|e|panic!("{}: {}",path.display(),e.emit_to_string(&source)));
            let group=match name {
                "preview_front_max.wgsl" | "preview_halation_resident.wgsl"
                | "export_halation_vertical4.wgsl" | "export_halation_horizontal4.wgsl"
                | "fused_print_scan.wgsl" | "scan_mono1d.wgsl"
                | "preview_physical_combine.wgsl" | "front_max_fused.wgsl"
                | "hanatos_headroom_fused.wgsl" | "halation_finish_log.wgsl"
                | "halation_finish_log_pack.wgsl" | "scatter_mix_pack.wgsl" => Some([POINT_WORKGROUP_SIZE,1,1]),
                "preview_scatter_boxes.wgsl" | "grain_layers.wgsl" | "grain.wgsl" => Some([16,16,1]),
                _ => None,
            };
            if let Some(group)=group {
                if matches!(name, "halation_finish_log_pack.wgsl" | "scatter_mix_pack.wgsl") {
                    assert_eq!(module.entry_points.len(), 2, "{name}");
                    assert_eq!(module.entry_points[1].name, "region_grid");
                    assert_eq!(module.entry_points[1].workgroup_size, [16, 16, 1]);
                } else {
                    assert_eq!(module.entry_points.len(),1,"{name}");
                }
                let entry=&module.entry_points[0];
                assert_eq!(entry.name,"main","{name}");
                assert_eq!(entry.stage,wgpu::naga::ShaderStage::Compute,"{name}");
                assert_eq!(entry.workgroup_size,group,"{name}");
            }
            wgpu::naga::valid::Validator::new(wgpu::naga::valid::ValidationFlags::all(),wgpu::naga::valid::Capabilities::all())
                .validate(&module).unwrap_or_else(|e|panic!("{}: {}",path.display(),e.emit_to_string(&source)));
        }
        // Optical resampling is spatial. Spectral table/fused kernels are point passes.
        // The split FIR is pointwise, the 4x4 scatter pack is spatial
        // and the scalar/fused preview maximums are reduction modules.
        assert_eq!((points,spatial,reductions,gathers),(42,15,3,1));
    }
}

#[cfg(test)]
mod density_tail_tests {
    use super::decode_density_samples;
    use crate::FilmDensitySample;
    #[test]
    fn appended_samples_keep_ids_and_exact_values() {
        let samples = [FilmDensitySample { index: 9, x: 0, y: 0 }, FilmDensitySample { index: 3, x: 1, y: 1 }];
        let values = [-0.0f32, 0.25, 12., -1., 2., 3.];
        let actual = decode_density_samples(&samples, bytemuck::cast_slice(&values)).unwrap();
        assert_eq!(actual, vec![(9, [-0., 0.25, 12.]), (3, [-1., 2., 3.])]);
        assert_eq!(actual[0].1[0].to_bits(), (-0.0f32).to_bits());
        assert!(decode_density_samples(&samples, &[0; 12]).is_none());
        assert!(decode_density_samples(&samples, bytemuck::cast_slice(&[f32::NAN; 6])).is_none());
    }
    #[test]
    fn image_shaders_never_infer_pixel_count_from_extended_buffer() {
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../spektrafilm-shaders/wgsl");
        for entry in std::fs::read_dir(dir).unwrap() {
            let path = entry.unwrap().path();
            if path.extension().is_some_and(|s| s == "wgsl") {
                // The only new use of a binding's physical length is a
                // fail-closed guard. It must never supply a loop bound,
                // pixel count, stride or output offset. In particular,
                // replacing a logical bound with such a guard is unsafe:
                // exercise all the capture-tail sentinels on GPU below.
                let source = std::fs::read_to_string(&path).unwrap();
                let mut without_guards = String::new();
                for line in source.lines() {
                    let line = line.trim();
                    if line.starts_with("if ") && line.contains("arrayLength")
                        && ["{ return; }", "{ return 0.0; }", "{ return vec3<f32>(0.0); }", "{ break; }"]
                            .iter().any(|suffix| line.ends_with(suffix))
                        && !line.contains('[') && line.matches(';').count() == 1 { continue; }
                    without_guards.push_str(line);
                }
                assert!(!without_guards.contains("arrayLength"), "{} must preserve image-prefix bounds", path.display());
            }
        }
    }
}

#[cfg(all(test, feature = "resource-audit", feature = "wgpu-backend"))]
mod observed_owner_gpu_tests {
    use super::*;
    /// Requires a real supported adapter. An unavailable device fails rather
    /// than silently claiming GPU validation. Run explicitly, serially.
    #[test]
    #[ignore = "requires explicit actual-GPU validation window"]
    fn generic_dispatch_owner_scope_real_gpu() {
        let backend = WgpuBackend::new().expect("real GPU adapter required");
        let audit = crate::resource_audit::ThreadResourceAudit::begin().unwrap();
        static SHADER: &str = "@group(0) @binding(0) var<storage, read_write> data: array<f32>; @compute @workgroup_size(256) fn main(@builtin(global_invocation_id) id: vec3<u32>) { if (id.x < arrayLength(&data)) { data[id.x] = data[id.x] + 1.0; } }";
        for _ in 0..2 {
            let output = backend.dispatch_compute(SHADER, &[GpuBuffer {
                data: bytemuck::cast_slice(&[1.0f32, 2.0, 3.0]).to_vec(),
                binding_type: wgpu::BufferBindingType::Storage { read_only: false },
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
            }], 3, 0);
            assert_eq!(output, [2.0, 3.0, 4.0]);
        }
        let s = audit.finish();
        assert_eq!(s.observed_dispatch_owners.completed_scopes, 2);
        assert_eq!(s.observed_dispatch_owners.invalid_scopes, 0);
        assert_eq!(s.observed_dispatch_owners.uncertain_submission_scopes, 0);
        assert_eq!(s.observed_dispatch_owners.maximum_completed_scope_peak_bytes, Some(24));
        assert_eq!(s.cumulative_buffer_descriptor_bytes, 48);
        let owners = s.resident_buffer_owners;
        assert!(owners.valid && owners.quiescent);
        assert_eq!(owners.peak_descriptor_bytes, Some(24));
        assert_eq!(owners.live_descriptor_bytes, Some(0));
        assert_eq!(owners.completed_submissions, 2);
        assert_eq!(owners.uncertain_submissions, 0);
        assert_eq!(s.logical_live_owner_peak, None); assert_eq!(s.physical_driver_peak, None);
    }
    #[test]
    #[ignore = "requires explicit actual-GPU validation window"]
    fn multi_blur_resident_owners_real_gpu() {
        let backend = WgpuBackend::new().expect("real GPU adapter required");
        let audit = crate::resource_audit::ThreadResourceAudit::begin().unwrap();
        let input = ImageBuf { width: 4, height: 4, data: vec![0.25; 4 * 4 * 3] };
        let outputs = backend.gaussian_blur_multi_gpu(&input, &[0.5, 1.0, 2.0]);
        assert_eq!(outputs.len(), 3);
        for output in outputs { assert!(output.data.iter().all(|v| (*v as f64 - 0.25).abs() < 1e-5)); }
        let s = audit.finish(); let owners = s.resident_buffer_owners;
        assert!(owners.valid && owners.quiescent);
        assert_eq!(owners.completed_submissions, 1);
        assert_eq!(owners.uncertain_submissions, 0);
        assert_eq!(owners.live_descriptor_bytes, Some(0));
        // This fixture constructs every buffer before encoding; all descriptors
        // coexist, including per-sigma uniforms/kernels and all readbacks.
        assert_eq!(owners.peak_descriptor_bytes, Some(s.cumulative_buffer_descriptor_bytes));
        assert_eq!(s.logical_live_owner_peak, None); assert_eq!(s.physical_driver_peak, None);
    }

}

#[cfg(all(test,feature="wgpu-backend"))]
mod neutral_media_shader_tests {
    use super::*;
    fn f32s(bytes:&mut Vec<u8>,values:&[f32]) {bytes.extend_from_slice(bytemuck::cast_slice(values));}
    fn leading(n:u32)->Vec<u8> {let mut b=Vec::new();for x in [n,1,0]{b.extend_from_slice(&x.to_le_bytes());}b}
    #[test]
    #[ignore="requires serialized real Vulkan execution window"]
    fn neutral_print_shader_uses_fixed_gray_gain_and_additive_preflash() {
        let gpu=WgpuBackend::new().expect("real GPU required, no silent skip");
        let placeholder=[0f32;3];
        for rgb in [[0.1f32,0.18,0.5],[1e-10f32,1e-8,10000.]] {
        let log=rgb.map(|v|v.log10());
        for exposure in [1f32,4.] {
            let mut uniform=leading(1);f32s(&mut uniform,&[exposure]);
            f32s(&mut uniform,&[0.01,0.02,0.03,0.]);
            f32s(&mut uniform,&[1.,-1.,-4.,2.]);f32s(&mut uniform,&[0.8,1.,1.2,0.]);
            let out=gpu.dispatch_compute(include_str!("../../spektrafilm-shaders/wgsl/print_spectral.wgsl"),&[
                GpuBuffer::uniform(&uniform),GpuBuffer::storage_ro(bytemuck::cast_slice(&log)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),
                GpuBuffer::storage_rw(&[0u8;12])],1,6);
            for c in 0..3 {
                let raw_log=(0.1f64*0.18/(rgb[c] as f64)).log10().clamp(-4.,2.);
                let expected=(10f64.powf(raw_log)*exposure as f64*[0.8,1.,1.2][c]+[0.01,0.02,0.03][c]+1e-10).log10();
                assert!((out[c] as f64-expected).abs()<2e-6,"channel {c}: {} != {expected}",out[c]);
            }
        }
        }
    }
    #[test]
    #[ignore="requires serialized real Vulkan execution window"]
    fn neutral_scan_shader_log_rgb_and_negative_density_are_distinct() {
        let gpu=WgpuBackend::new().expect("real GPU required, no silent skip");
        let placeholder=[0f32;3];
        for mode in [1f32,2.] {
            let source=if mode==1. {[-10f32,-2.,-0.3,0.,0.5,1.]}else{[0.1f32,0.4,0.9,1.1,1.2,3.3]};
            let mut uniform=leading(2);f32s(&mut uniform,&[1.]);
            for column in [[1.,0.,0.,0.],[0.,1.,0.,0.],[0.,0.,1.,0.]]{f32s(&mut uniform,&column);}
            f32s(&mut uniform,&[1.,0.,0.,1.]);f32s(&mut uniform,&[mode,0.,0.,0.]);
            f32s(&mut uniform,&[0.1,0.2,0.3,0.]);f32s(&mut uniform,&[1.,2.,3.,1.]);f32s(&mut uniform,&[1.,2.,0.5,1.]);
            let out=gpu.dispatch_compute(include_str!("../../spektrafilm-shaders/wgsl/scan_spectral.wgsl"),&[
                GpuBuffer::uniform(&uniform),GpuBuffer::storage_ro(bytemuck::cast_slice(&source)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),GpuBuffer::storage_ro(bytemuck::cast_slice(&placeholder)),
                GpuBuffer::storage_rw(&[0u8;24])],2,8);
            for i in 0..6 {
                let c=i%3;let expected=if mode==1. {(10f64.powf(source[i] as f64)-1e-10).max(0.)}
                else {((source[i] as f64-[0.1,0.2,0.3][c])/[1.,2.,3.][c]).clamp(0.,1.).powf([1.,2.,0.5][c])};
                assert!((out[i] as f64-expected).abs()<5e-6,"mode {mode} channel {i}: {} != {expected}",out[i]);
            }
        }
    }
}

#[cfg(all(test, feature="wgpu-backend"))]
mod resident_attempt_telemetry_tests {
    use super::*;
    use std::sync::atomic::{AtomicBool, Ordering};

    #[test]
    fn first_submit_unwind_is_reported_without_weakening_quarantine() {
        let healthy=AtomicBool::new(true);
        let uncertain=AtomicBool::new(false);
        let before=THREAD_SUBMITS.with(|v|v.get());
        let (result,failure)=observe_resident_attempt(|| {
            let _batch=ResidentBatchAttempt {stage:ResidentStage::Front,start:std::time::Instant::now(),completed:false};
            let _submission=SubmittedWork { in_flight: None, healthy: &healthy,completion_uncertain:&uncertain,completed:false,
                #[cfg(feature="resource-audit")] owner:None,
                #[cfg(feature="resource-audit")] pending_writes:None};
            let _submit=failure_trace::Span::new(failure_trace::Step::Submit);
            // A driver panic before record_submit() must not need a fabricated count.
            panic!("synthetic first-submit unwind");
        });
        assert!(result.is_err());
        assert_eq!(THREAD_SUBMITS.with(|v|v.get()),before);
        let failure=failure.expect("first submit failure belongs to this attempt");
        assert_eq!(failure.stage,ResidentStage::Front);
        assert_eq!(failure.detail.kind,failure_trace::Kind::SubmitUnwind);
        assert!(failure.detail.submit_ms.is_finite() && failure.detail.submit_ms>=0.);
        assert!(uncertain.load(Ordering::Acquire));
        assert!(!healthy.load(Ordering::Acquire));
        assert!(THREAD_RESIDENT_FAILURE.with(|v|v.get()).is_none());
    }

    #[test]
    fn empty_and_rejected_attempts_cannot_inherit_old_failure() {
        let (_,old)=observe_resident_attempt(|| {
            let _batch=ResidentBatchAttempt {stage:ResidentStage::Scan,start:std::time::Instant::now(),completed:false};
            failure_trace::fail(failure_trace::Kind::MapTimeout);
            panic!("synthetic map timeout");
        });
        let old=old.unwrap();
        // Include stale data left by a different caller of the resident backend.
        THREAD_RESIDENT_FAILURE.with(|v|v.set(Some(old)));
        let (cpu,failure)=observe_resident_attempt(|| 7);
        assert_eq!(cpu.unwrap(),7);assert!(failure.is_none());
        THREAD_RESIDENT_FAILURE.with(|v|v.set(Some(old)));
        let calls=std::cell::Cell::new(0);
        let (rejected,failure)=observe_resident_attempt(|| only_when_adapter_allowed(false,|| {
            calls.set(calls.get()+1);Some(7)
        }));
        assert_eq!(rejected.unwrap(),None);assert_eq!(calls.get(),0);
        assert!(failure.is_none());
        assert!(THREAD_RESIDENT_FAILURE.with(|v|v.get()).is_none());
        assert_eq!(failure_trace::snapshot().kind,failure_trace::Kind::UnknownUnwind);
    }
}

#[cfg(all(test, feature="wgpu-backend"))]
mod adapter_filter_contract_tests {
    use super::only_when_adapter_allowed;
    #[test] fn rejected_adapter_never_requests_device() {
        let calls=std::cell::Cell::new(0);
        assert_eq!(only_when_adapter_allowed(false, || { calls.set(calls.get()+1); Some(7) }),None);
        assert_eq!(calls.get(),0);
        assert_eq!(only_when_adapter_allowed(true, || { calls.set(calls.get()+1); Some(7) }),Some(7));
        assert_eq!(calls.get(),1);
    }
}

#[cfg(all(test, feature="wgpu-backend"))]
mod physical_channel_tests {
    use super::*;
    fn one_dimensional(source: &str) -> String {
        source.replace("@workgroup_size(16, 16)", "@workgroup_size(256)")
            .replace("let x = gid.x;", "let x = gid.x % params.width;")
            .replace("let y = gid.y;", "let y = gid.x / params.width;")
    }
    // Exact former RGB convolution, retained as the GPU-to-GPU reference.
    fn former_rgb(source: &str) -> String {
        one_dimensional(source).replace("var sum = 0.0;", "var sum = vec3<f32>(0.0);")
            .replace("sum += w * input[idx + channel];", "sum.x += w * input[idx]; sum.y += w * input[idx+1u]; sum.z += w * input[idx+2u];")
            .replace("output[out_idx + channel] = sum;", "output[out_idx]=sum.x; output[out_idx+1u]=sum.y; output[out_idx+2u]=sum.z;")
    }
    #[test]
    #[ignore="requires explicit Vulkan device (software adapter is acceptable but not a phone benchmark)"]
    fn selected_channel_matches_former_rgb_all_components() {
        let gpu=WgpuBackend::new().expect("Vulkan device required, no silent skip");
        let hs=include_str!("../../spektrafilm-shaders/wgsl/halation_blur_h.wgsl");
        let vs=include_str!("../../spektrafilm-shaders/wgsl/halation_blur_v.wgsl");
        let new:Vec<&'static str>=[hs,vs].map(|s|Box::leak(one_dimensional(s).into_boxed_str()) as &'static str).into();
        let old:Vec<&'static str>=[hs,vs].map(|s|Box::leak(former_rgb(s).into_boxed_str()) as &'static str).into();
        let (w,h)=(13u32,11u32); let n=(w*h) as usize;
        for fixture in 0..4 {
            let input:Vec<f32>=(0..n*3).map(|i|match fixture {
                0=>0.37, 1=>if i/3==n/2 {1.0}else{0.0},
                2=>if i/3%w as usize==0 {2.0}else{-0.1},
                _=>((i*7919%997) as f32)/997.0,
            }).collect();
            for (component,sigma) in [0.1f32,0.7,2.99,3.0,4.3,10.,20.,30.,40.,80.,133.,194.5].into_iter().enumerate() {
                let c=component%3; let r=crate::back_reflection_fir_radius(sigma).unwrap();
                let kernel=physical_fir_kernel(sigma,r);
                let params=[w,h,r,u32::from(sigma<3.)|((c as u32)<<1)];
                let mut a=input.clone();let mut b=input.clone();
                for axis in 0..2 {
                    let dispatch=|shader, data:&[f32]|gpu.dispatch_compute(shader,&[
                        GpuBuffer::uniform(bytemuck::cast_slice(&params)),
                        GpuBuffer::storage_ro(bytemuck::cast_slice(data)),
                        GpuBuffer::storage_ro(bytemuck::cast_slice(&kernel)),
                        GpuBuffer::storage_rw(bytemuck::cast_slice(&vec![123f32;n*3]))],w*h,3);
                    a=dispatch(new[axis],&a); b=dispatch(old[axis],&b);
                    for i in 0..n { assert_eq!(a[i*3+c].to_bits(),b[i*3+c].to_bits(),"fixture={fixture} component={component} axis={axis} pixel={i}"); }
                }
                let plane:Vec<f32>=input.chunks_exact(3).map(|p|p[c]).collect();
                let a=gpu.physical_blur_axis(&plane,w,h,sigma,true,1<<20,&mut||true).unwrap();
                let a=gpu.physical_blur_axis(&a,w,h,sigma,false,1<<20,&mut||true).unwrap();
                for i in 0..n {assert_eq!(a[i].to_bits(),b[i*3+c].to_bits(),"packed plane mismatch {fixture}/{component}/{i}");}
            }
        }
        // Signed PSF weights must accumulate without intermediate clamping.
        // Poison untouched channels: the optimized consumer must not read them.
        let mut accumulated=vec![99f32;3]; let mut expected=[0f32;3];
        for k in 0..12 {
            let c=k%3; let weight=if k>=9 {-0.25f32}else{0.5f32};
            let mut bytes=bytemuck::cast_slice(&[1u32,u32::from(k==0),c as u32,0]).to_vec();
            let mut scale=[0f32;4];scale[c]=weight;bytes.extend_from_slice(bytemuck::cast_slice(&scale));
            let mut src=[f32::NAN;3];src[c]=(k+1) as f32;
            accumulated=gpu.dispatch_compute(include_str!("../../spektrafilm-shaders/wgsl/halation_accumulate.wgsl"),&[
                GpuBuffer::uniform(&bytes),GpuBuffer::storage_ro(bytemuck::cast_slice(&src)),
                GpuBuffer::storage_rw(bytemuck::cast_slice(&accumulated))],1,2);
            expected[c]+=weight*src[c];
            assert_eq!(accumulated,expected);
        }
        let mut checkpoints = 0;
        let (cancelled, failure) = observe_resident_attempt(|| gpu.physical_blur_axis_with_context(
            &[1.], 1, 1, 1., true, 1 << 20, &mut || { checkpoints += 1; checkpoints == 1 }, Some((3, 2))));
        assert!(cancelled.unwrap().is_none());
        assert!(failure.is_none(), "completed work followed by cancellation is not a GPU failure");
        assert!(THREAD_BLUR_CONTEXT.with(std::cell::Cell::get).is_none());
        assert!(gpu.physical_blur_axis(&[1.],1,1,1.,true,0,&mut||true).is_none());
        assert!(gpu.physical_blur_axis(&[1.],1,1,1.,true,1<<20,&mut||false).is_none());
    }
}

#[cfg(test)]
#[path = "recovery_tests.rs"]
mod recovery_tests;
