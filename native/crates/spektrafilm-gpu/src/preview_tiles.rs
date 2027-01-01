//! One refined frame, on one worker. This scope lives **only** around the main
//! tile loop. Prepasses, quick previews and export never consume a negative.
//! Caller owns the photographic key (source, transforms, film through grain,
//! seed, sampling and tiling) and admits the sum of all expanded RGB planes.
use super::WgpuBackend;
use std::{cell::RefCell, marker::PhantomData, rc::Rc};
use wgpu::{Buffer, Device};

#[derive(Debug)]
struct Plane {
    rect: [u32; 4],
    buffer: Buffer,
}

/// Independent, immutable copies of the post-grain f32 density tiles. This is
/// moved into a scope and returned only on success, never shared across jobs.
#[derive(Debug)]
pub struct PreviewNegative {
    device: Device,
    bytes: u64,
    planes: Vec<Plane>,
}

impl PreviewNegative {
    pub fn bytes(&self) -> u64 { self.bytes }
}

struct Frame {
    negative: PreviewNegative,
    limit: u64,
    expected: usize,
    completed: usize,
    in_flight: bool,
    replaying: bool,
}

thread_local! {
    static FRAME: RefCell<Option<Frame>> = const {RefCell::new(None)};
}

/// Dropping the scope discards all captures, including on cancellation or panic.
/// Like the tile scratch pool, this guard cannot migrate between workers.
#[must_use]
pub struct PreviewTileScope {
    #[cfg(not(feature = "resource-audit"))]
    _scratch: super::export_tiles::Scope,
    _worker: PhantomData<Rc<()>>,
    replaying: bool,
    active: bool,
}

/// Owned by a single leased original-image context. Carries no command,
/// completion state, thread-local guard or negative across the JNI boundary.
pub struct OriginalScratch {
    #[cfg(not(feature = "resource-audit"))]
    pool: super::export_tiles::Pass,
}

impl OriginalScratch {
    pub fn bytes(&self) -> u64 {
        #[cfg(not(feature = "resource-audit"))]
        { self.pool.bytes() }
        #[cfg(feature = "resource-audit")]
        { 0 }
    }
}

impl PreviewTileScope {
    pub fn replaying(&self) -> bool { self.replaying }

    fn take(&mut self) -> Option<Frame> {
        if !std::mem::take(&mut self.active) { return None; }
        FRAME.with(|slot| slot.take())
    }

    /// Call only after all output tiles have been validated and the request
    /// is still current. Partial, failed and under/over-budget taps are invalid.
    pub fn finish(mut self) -> Option<PreviewNegative> {
        let pass = self.take()?;
        (pass.limit != 0 && !pass.in_flight && pass.completed == pass.expected
            && pass.negative.planes.len() == pass.expected
            && pass.negative.bytes == pass.limit).then_some(pass.negative)
    }
}

impl Drop for PreviewTileScope {
    fn drop(&mut self) { drop(self.take()); }
}

impl WgpuBackend {
    /// Pass completed storage through a serial prefix, where a different
    /// plane layout or memory cap may apply. Only the suffix plan's own
    /// admitted storage may be returned.
    pub fn with_original_prefix<T>(
        &self, scratch: &mut Option<OriginalScratch>, pixels: usize, run: impl FnOnce() -> T,
    ) -> T {
        #[cfg(feature = "resource-audit")]
        { let _ = (scratch, pixels); run() }
        #[cfg(not(feature = "resource-audit"))]
        {
            let old = scratch.take().map(|v| v.pool);
            let (result, next) = super::export_tiles::between_phases(&self.device, true, old, run);
            if self.is_healthy() && !self.completion_uncertain() {
                *scratch = next.and_then(|p| p.retarget(&self.device, original_plane_limit(pixels), false))
                    .map(|pool| OriginalScratch { pool });
            }
            result
        }
    }

    /// Reuse completed slots across adjacent prefix and suffix scopes
    /// on this thread. A physical pass retires incompatible storage.
    #[cfg(not(feature = "resource-audit"))]
    #[must_use]
    pub fn export_phase_scope(&self) -> impl Drop + use<> {
        super::export_tiles::export_phases(&self.device)
    }

    /// The issuing caller holds the original execution reservation until
    /// session teardown. Slots are reused for storage only, never for pixels.
    pub fn original_tile_scope(&self, count: usize, pixels: usize, previous: Option<OriginalScratch>)
        -> PreviewTileScope {
        let mut scope = self.preview_tile_scope_sized(count, 0, None, pixels);
        #[cfg(not(feature = "resource-audit"))]
        if let Some(old) = previous.filter(|_| self.is_healthy() && !self.completion_uncertain()) {
            scope._scratch.resume(&self.device, original_plane_limit(pixels), old.pool);
        }
        #[cfg(feature = "resource-audit")]
        let _ = (&mut scope, pixels, previous);
        scope
    }

    pub fn finish_original_tiles(&self, mut scope: PreviewTileScope, pixels: usize)
        -> Option<OriginalScratch> {
        let pass = scope.take()?;
        if !self.is_healthy() || self.completion_uncertain() || pass.negative.device != self.device
            || pass.replaying || pass.limit != 0 || !pass.negative.planes.is_empty()
            || pass.in_flight || pass.expected == 0 || pass.completed != pass.expected {
            return None;
        }
        #[cfg(not(feature = "resource-audit"))]
        { Some(OriginalScratch { pool: scope._scratch.park(&self.device, original_plane_limit(pixels))? }) }
        #[cfg(feature = "resource-audit")]
        { let _ = pixels; None }
    }

    pub fn can_replay_preview(&self, old: &PreviewNegative, count: usize, bytes: u64) -> bool {
        !cfg!(feature = "resource-audit") && self.is_healthy() && self.device == old.device
            && bytes != 0 && old.bytes == bytes && old.planes.len() == count
    }

    /// A zero byte allowance enables only scratch recycling. Both capture and
    /// replay are optional; no portable snapshot exists across GPU devices.
    pub fn preview_tile_scope(&self, count: usize, bytes: u64,
        previous: Option<PreviewNegative>) -> PreviewTileScope {
        self.preview_tile_scope_sized(count, bytes, previous, 0)
    }

    /// `max_expanded_pixels` must come from the same admitted plan as the
    /// tiles, including their halos. A zero hint preserves demand sizing.
    pub fn preview_tile_scope_sized(&self, count: usize, bytes: u64,
        previous: Option<PreviewNegative>, max_expanded_pixels: usize) -> PreviewTileScope {
        #[cfg(feature = "resource-audit")]
        let _ = max_expanded_pixels;
        let mut guard = PreviewTileScope {
            #[cfg(not(feature = "resource-audit"))]
            _scratch: super::export_tiles::begin(&self.device, original_plane_limit(max_expanded_pixels)),
            _worker: PhantomData,
            replaying: false,
            active: false,
        };
        if cfg!(feature = "resource-audit") { return guard; }
        let old = previous.filter(|n| self.can_replay_preview(n, count, bytes));
        guard.replaying = old.is_some();
        let mut negative = old.unwrap_or_else(|| PreviewNegative {
            device: self.device.clone(), bytes: 0, planes: Vec::new(),
        });
        // Keep bookkeeping bounded independently of unusual image shapes.
        let limit = if bytes > 0 && (1..=256).contains(&count)
            && (guard.replaying || negative.planes.try_reserve_exact(count).is_ok()) {
            bytes
        } else { 0 };
        FRAME.with(|slot| {
            let mut frame = slot.borrow_mut();
            assert!(frame.is_none(), "nested preview tile scope");
            *frame = Some(Frame { negative, limit, expected: count, completed: 0,
                in_flight: false, replaying: guard.replaying });
        });
        guard.active = true;
        guard
    }
}

#[cfg(not(feature = "resource-audit"))]
fn original_plane_limit(pixels: usize) -> u64 {
    if (1..=crate::ORIGINAL_PATCH_PIXELS as usize).contains(&pixels) {
        (pixels as u64 * 12).next_multiple_of(wgpu::MAP_ALIGNMENT)
    } else {
        0
    }
}

pub(super) fn replaying(device: &Device) -> bool {
    FRAME.with(|slot| slot.borrow().as_ref().is_some_and(|pass|
        pass.replaying && !pass.in_flight && pass.negative.device == *device))
}

#[derive(Default)]
pub(super) struct Tile {
    pub(super) pool: bool,
    pub(super) replay: Option<Buffer>,
    capture: Option<[u32; 4]>,
    snapshot: Option<Plane>,
}

impl Tile {
    /// A capture/replay always refers to the full expanded plane, even when
    /// the caller only publishes a small center rectangle.
    pub(super) fn scratch_only(&self) -> bool {
        self.capture.is_none() && self.replay.is_none()
    }

    /// Claim the next tile before any checkpoint. A failed command leaves
    /// in_flight set, so even an accidental finish() cannot publish the frame.
    pub(super) fn begin(device: &Device, p: &crate::FilmChainParams<'_>) -> Option<Self> {
        FRAME.with(|slot| {
            let mut frame = slot.borrow_mut();
            let Some(pass) = frame.as_mut() else { return Some(Self::default()); };
            if std::mem::replace(&mut pass.in_flight, true)
                || pass.negative.device != *device || pass.completed >= pass.expected {
                return None;
            }
            let mut tile = Self { pool: true, ..Self::default() };
            let (w, h) = (p.image.width(), p.image.height());
            let bytes = u64::from(w).checked_mul(u64::from(h))?.checked_mul(12)?;
            let rect = p.multiscale_origin.map(|[x, y]| [x, y, w, h]);
            if pass.replaying {
                let old = pass.negative.planes.get(pass.completed)?;
                if old.rect != rect? || old.buffer.size() != bytes { return None; }
                tile.replay = Some(old.buffer.clone());
            } else if pass.limit > 0 {
                if rect.is_some() && pass.negative.bytes.checked_add(bytes)? <= pass.limit {
                    tile.capture = rect;
                } else {
                    // A missed capture must not break an otherwise valid render.
                    pass.limit = 0;
                }
            }
            Some(tile)
        })
    }

    #[cfg(not(feature = "resource-audit"))]
    pub(super) fn tap(&mut self, device: &Device, encoder: &mut wgpu::CommandEncoder,
        source: &Buffer, size: u64) {
        let Some(rect) = self.capture else { return; };
        use super::CensusDeviceExt;
        let buffer = device.census_create_buffer(&wgpu::BufferDescriptor {
            label: Some("preview_post_grain"), size,
            usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::COPY_SRC,
            mapped_at_creation: false,
        });
        encoder.copy_buffer_to_buffer(source, 0, &buffer, 0, size);
        self.snapshot = Some(Plane { rect, buffer });
    }

    pub(super) fn complete(self) {
        if !self.pool { return; }
        FRAME.with(|slot| {
            let mut frame = slot.borrow_mut();
            let Some(pass) = frame.as_mut() else { return; };
            if let Some(plane) = self.snapshot {
                pass.negative.bytes += plane.buffer.size();
                pass.negative.planes.push(plane);
            }
            pass.completed += 1;
            pass.in_flight = false;
        });
    }
}


/// Only the waits change. Leave full-resolution, long FIR, reference, and
/// physical PSF optical schedules alone (physical_rgb keeps `optics` and
/// `optics_to_density` off while allowing bounded non-physical stages).
/// All scratch retirement fences remain in place. Never enable export optical kernels.
#[derive(Default, Clone, Copy, Debug, PartialEq)]
pub(super) struct Batches {
    pub camera_mix: bool,
    pub optics: bool,
    pub dir: bool,
    pub tail: bool,
    pub optics_to_density: bool,
    pub grain_to_tail: bool,
}

impl Batches {
    /// Only the post-DIR dispatches operate on the packed finish. Keep
    /// front/camera separate and exclude every full-input shortcut.
    pub fn for_original_finish(p: &crate::FilmChainParams<'_>, packed_pixels: u32) -> Self {
        let finish = Self::for_tile(p, packed_pixels);
        Self { tail: finish.tail, grain_to_tail: finish.grain_to_tail, ..Self::default() }
    }

    pub fn for_tile(p: &crate::FilmChainParams<'_>, pixels: u32) -> Self {
        if cfg!(feature = "resource-audit") || !p.stage_batched || p.multiscale_origin.is_none()
            || pixels > 1024 * 1024 || p.camera_lens_blur_px.is_some()
        {
            return Self::default();
        }
        let physical_rgb = p.start_at == crate::ChainStart::Rgb
            && p.halation.as_ref().is_some_and(|h| h.back_reflection.is_some());
        // A precomputed field needs a single pointwise bilinear mix. Its
        // upload and GPU crop are both reserved during the main tile phase.
        let camera_mix = p.diffusion_scattered.is_some() && p.diffusion.is_none()
            && p.neutral_media.is_none();
        let optics = !physical_rgb && p.halation.as_ref().is_some_and(|h| {
            h.halation_n_bounces <= 4
                && (0.0..=8.0).contains(&h.scatter_core_px)
                && (0.0..=8.0).contains(&h.scatter_tail_px)
                && (0.0..=8.0).contains(&(h.halation_first_sigma_px * (h.halation_n_bounces as f32).sqrt()))
        });
        // The three tail sigmas extend to 2.7684 * tail_px. Require
        // multiscale sampling and keep a separate exit fence after DIR.
        let dir = p.dir_couplers.as_ref().is_some_and(|d| {
            (0.0..=4.0).contains(&d.diffusion_size_px)
                && (0.0..=12.0).contains(&d.diffusion_tail_px)
        });
        let tail = (p.scan_film || p.print_grid.is_some()) && p.scan_grid.is_some()
            && p.gamut.as_ref().is_none_or(|g| g.mode == 3)
            && p.enlarger_diffusion.is_none() && p.enlarger_scattered.is_none()
            && p.neutral_media.is_none() && p.glare.is_none()
            && p.scanner_lens_blur_px.is_none_or(|s| (0.0..=2.0).contains(&s))
            && p.unsharp.is_none_or(|u| (0.0..=2.0).contains(&u.sigma_px));
        // Only the checked, strided preview can use these shorter schedules.
        // Keep packed preview as the independent reference and leave export,
        // the unbounded physical path and all scratch retirement fences alone.
        let strided = matches!(p.image, crate::ChainImage::Preview(_));
        // At most two scatter and three reflection blurs. With ceil(3*sigma)
        // the five radii are at most 3, 3, 12, 17, 21, or 117 taps per axis:
        // less than the previous 3 * (2 * 24 + 1) bound. FilmDensity is the
        // existing completion point for both optical scratch buffers.
        let optics_to_density = strided && optics && p.halation.as_ref().is_some_and(|h| {
            h.halation_n_bounces <= 3 && h.scatter_core_px <= 1.0
                && h.scatter_tail_px <= 1.0 && (0.0..=4.0).contains(&h.halation_first_sigma_px)
        });
        // This grain variant only uses the existing A/B planes. In particular
        // microstructure would keep a third image alive during the final map.
        // Bound the extra work and never delay full spectral fallback.
        let grain_to_tail = strided && tail && p.scanner_lens_blur_px.is_none()
            && p.unsharp.is_none() && p.grain.as_ref().is_none_or(|g| {
                g.microstructure.is_none() && (0.0..=1.5).contains(&g.grain_blur)
                    && g.n_sub_layers <= 4 && g.sublayers.as_ref().is_none_or(|sl| sl.n_points <= 256)
            });
        Self { camera_mix, optics, dir, tail, optics_to_density, grain_to_tail }
    }
}
