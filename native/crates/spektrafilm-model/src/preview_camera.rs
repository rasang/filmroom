//! Preview-only camera diffusion. Keep the original d × d box grid, samples,
//! kernel bank, channel coefficients and accumulation order. Bound only the
//! Gaussian scratch after the global box reduction has finished.
use super::{ImageBuf, blur_preview_field_controlled_progress};
use spektrafilm_gpu::{ComputeBackend, DiffusionGpuPlan};

const SIDE: usize = 768;

/// One choice for both allocation accounting and execution. The default
/// keeps existing original-resolution and zoom callers unchanged.
#[derive(Clone, Copy)]
pub struct Grid {
    edge: u32,
    refined: bool,
}
impl Grid {
    pub fn new(edge: u32, refined: bool) -> Self {
        Self { edge, refined }
    }

    /// A settled 1536-tier frame need not have a side of exactly 1536
    /// (borders, rounding, small sources). Only a full-density camera can
    /// exceed 1 MP in this tier. Keep the zoom and original policy unchanged.
    pub fn tiled(self, pixels: u64) -> bool {
        if self.edge > 1536 {
            pixels > 1536 * 1024
        } else {
            self.refined && pixels > 1024 * 1024
        }
    }

    /// The accumulator and f64 small image overlap briefly at finish (48 B/px).
    /// The accumulator then drops. Keep the small image (24 B/px) and the final
    /// f32 field (12 B/px), plus the existing full Gaussian allowance on exactly
    /// one expanded tile. Input taps, cached data and physical PSFs are separate.
    pub fn working_bytes(self, pixels: u64) -> Option<u64> {
        if !self.tiled(pixels) {
            return pixels.checked_mul(192);
        }
        let scratch = 192 * (SIDE * SIDE) as u64;
        Some(pixels.checked_mul(48)?.max(pixels.checked_mul(36)?.checked_add(scratch)?))
    }

    pub fn blur(
        self, backend: &dyn ComputeBackend, small: &ImageBuf, plan: &DiffusionGpuPlan,
        checkpoint: impl FnMut() -> bool, component_complete: impl FnMut(),
    ) -> Option<Vec<f32>> {
        if !self.tiled(u64::from(plan.small_w) * u64::from(plan.small_h)) {
            return blur_preview_field_controlled_progress(backend, small, plan, checkpoint, component_complete);
        }
        blur_tiles(backend, small, plan, SIDE, checkpoint, component_complete)
    }
}

pub fn tiled(edge: u32, pixels: u64) -> bool {
    Grid::new(edge, false).tiled(pixels)
}

pub fn working_bytes(edge: u32, pixels: u64) -> Option<u64> {
    Grid::new(edge, false).working_bytes(pixels)
}

pub fn blur(
    edge: u32, backend: &dyn ComputeBackend, small: &ImageBuf, plan: &DiffusionGpuPlan,
    checkpoint: impl FnMut() -> bool, component_complete: impl FnMut(),
) -> Option<Vec<f32>> {
    Grid::new(edge, false).blur(backend, small, plan, checkpoint, component_complete)
}

#[test]
fn refined_camera_opt_in_preserves_zoom_and_small_fields() {
    let grid = Grid::new(1536, true);
    assert!(!grid.tiled(768 * 768));
    assert!(!grid.tiled(1024 * 1024));
    assert!(grid.tiled(1024 * 1024 + 1));
    for h in [1023, 1024, 1025] {
        assert!(grid.tiled(1536 * h));
        assert!(!tiled(1536, 1536 * h));
    }
    assert!(Grid::new(1535, true).tiled(1535 * 1535));
    assert!(!Grid::new(2048, true).tiled(1536 * 1024));
    assert_eq!(grid.working_bytes(1536 * 1152), Some(168 * 1048576 + 786432));
    assert_eq!(grid.working_bytes(1536 * 1536), Some(189 << 20));
    assert_eq!(working_bytes(1536, 1536 * 1536), Some(432 << 20));
    assert_eq!(Grid::new(2048, true).working_bytes(2048 * 1536), working_bytes(2048, 2048 * 1536));
}

fn blur_tiles(
    backend: &dyn ComputeBackend, small: &ImageBuf, plan: &DiffusionGpuPlan, side: usize,
    mut checkpoint: impl FnMut() -> bool, mut component_complete: impl FnMut(),
) -> Option<Vec<f32>> {
    let (w, h) = (small.width as usize, small.height as usize);
    let samples = w.checked_mul(h)?.checked_mul(3)?;
    if samples == 0 || small.data.len() != samples || small.data.capacity() != samples
        || (plan.small_w, plan.small_h) != (small.width, small.height)
        || plan.sigmas.is_empty() || plan.sigmas.len() != plan.coeffs.len()
        || !spektrafilm_gpu::finite_f32(plan.coeffs.as_flattened()) || !checkpoint()
    {
        return None;
    }
    // The WGPU Gaussian uses ceil(3σ) on each axis. Never tile an infinite
    // support kernel (the CPU backend uses an IIR at σ >= 3).
    let mut radius = 0;
    for &sigma in &plan.sigmas {
        if !sigma.is_finite() || sigma < 0. || (!backend.is_gpu() && sigma >= 3.) {
            return None;
        }
        radius = radius.max((3.0_f32 * sigma).ceil() as usize);
    }
    if radius >= side.div_ceil(2) { return None; }

    // First and last tiles spend unused outer halo on real pixels. Each
    // interior core has every FIR tap it would have on the original grid.
    let span = |start: usize, end: usize| {
        let lo = start.saturating_sub(radius);
        let hi = (lo + side).min(end);
        (lo, hi, if hi == end { end } else { hi - radius })
    };
    let mut field = Vec::new();
    field.try_reserve_exact(samples).ok()?;
    if field.capacity() != samples { return None; }
    field.resize(samples, 0.);
    let mut y = 0;
    while y < h {
        let (top, bottom, next_y) = span(y, h);
        let mut x = 0;
        while x < w {
            if !checkpoint() { return None; }
            let (left, right, next_x) = span(x, w);
            let (tw, th) = (right - left, bottom - top);
            let mut tile = ImageBuf::new(tw as u32, th as u32);
            for (i, row) in tile.data.chunks_exact_mut(tw * 3).enumerate() {
                let offset = ((top + i) * w + left) * 3;
                row.copy_from_slice(&small.data[offset..offset + tw * 3]);
            }
            let last = next_x == w && next_y == h;
            // Each component keeps its exact f64 accumulation order. A capable
            // GPU can trim the readback to the pixels this tile actually owns.
            let core = [(x-left) as u32, (y-top) as u32, (next_x-x) as u32, (next_y-y) as u32];
            let (result, stride, origin) = if let Some(session) = backend.gaussian_blur_core_session(&tile, core) {
                let result = super::accumulate_shape::<false>([core[2], core[3]], plan, &mut checkpoint,
                    || if last { component_complete() }, session)?;
                (result, next_x-x, 0)
            } else {
                let result = blur_preview_field_controlled_progress(
                    backend, &tile, plan, &mut checkpoint, || if last { component_complete() },
                )?;
                (result, tw, (y-top)*tw + x-left)
            };
            if !checkpoint() || !spektrafilm_gpu::finite_f32(&result) { return None; }
            for row in y..next_y {
                let src = (origin + (row-y) * stride) * 3;
                let dst = (row * w + x) * 3;
                let len = (next_x - x) * 3;
                field[dst..dst + len].copy_from_slice(&result[src..src + len]);
            }
            x = next_x;
        }
        y = next_y;
    }
    checkpoint().then_some(field)
}

#[cfg(test)]
mod tests {
    use super::*;
    use spektrafilm_gpu::cpu_backend::CpuBackend;
    use spektrafilm_math::precision::from_f64;

    #[test]
    fn preview_camera_tiling_preserves_partial_edges_and_each_fir_seam() {
        for (w, h) in [(49, 37), (5, 52), (61, 7)] {
            let input = ImageBuf::from_data(w, h,
                (0..w*h*3).map(|i| from_f64((i*59 % 157) as f64 / 73. - 0.2)).collect());
            let plan = DiffusionGpuPlan {
                d: 4, small_w: w, small_h: h, p_s: 0.5,
                sigmas: vec![0.6, 2.1], coeffs: vec![[0.1, 0.3, 0.7], [0.9, 0.7, 0.3]],
            };
            let expected = blur_preview_field_controlled_progress(&CpuBackend, &input, &plan, || true, || {}).unwrap();
            let mut completed = 0;
            let actual = blur_tiles(&CpuBackend, &input, &plan, 24, || true, || completed += 1).unwrap();
            assert_eq!(actual, expected);
            assert_eq!(completed, plan.sigmas.len());
            let mut calls = 0;
            assert!(blur_tiles(&CpuBackend, &input, &plan, 24, || {
                calls += 1;
                calls < 9
            }, || panic!("cancelled before the last tile")).is_none());
            assert_eq!(calls, 9);
            assert!(blur_tiles(&CpuBackend, &input, &plan, 14, || true, || {}).is_none());
        }
    }

    #[test]
    fn preview_camera_peak_charges_the_full_padded_tile_and_preserves_small_plans() {
        const MIB: u64 = 1 << 20;
        let pixels = 1536 * 2048;
        assert_eq!(working_bytes(1536, pixels), Some(576 * MIB));
        assert_eq!(working_bytes(2048, pixels), Some(216 * MIB));
        assert_eq!(working_bytes(8192, pixels), Some(216 * MIB));
        assert_eq!(working_bytes(8192, 2*MIB), Some(180 * MIB));
        assert_eq!(working_bytes(8192, 1536*1024), Some(288 * MIB));
        assert_eq!(working_bytes(8192, 10*MIB), Some(480 * MIB));
        assert_eq!(working_bytes(8192, u64::MAX), None);
    }
}
