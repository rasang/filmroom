//! Cold-path policy for a tiled GPU print. No media, kernel radius, or
//! precision changes. Keep the original route on any failed preflight.
use super::{BAND_BYTES_PER_PIXEL, FIXED_BYTES, TilePlan, tile_cost, tile_count, tile_plan};
use crate::{
    gpu_edge::{self, EdgePlan},
    negative_preview::GpuDensityAssembly,
};

const MIB: u64 = 1024 * 1024;

pub(super) fn disk_fits(width: u32, height: u32, available: Option<u64>) -> bool {
    // Android already reserves the whole job. Re-check at the point of use
    // in case space changed: f32 RGB FilmLog + output + checkpoint + slack.
    let need = u64::from(width)
        .checked_mul(u64::from(height))
        .and_then(|n| n.checked_mul(36))
        .and_then(|n| n.checked_add(64 * MIB));
    need.zip(available).is_some_and(|(need, free)| free >= need)
}

#[allow(clippy::too_many_arguments)]
pub(super) fn split_reservation(
    width: u32,
    height: u32,
    halo: u32,
    radii: (u32, u32),
    full: TilePlan,
    budget: u32,
    binding: u64,
    live_bytes: u64,
    capture: Option<&GpuDensityAssembly>,
) -> Option<u64> {
    if full.whole || halo < 64 || tile_count(width, height, full) < 12 {
        return None;
    }
    let pixels = u64::from(width) * u64::from(height);
    let base = tile_cost(width, height, halo, full.width, full.rows);
    if base.expanded_pixels < pixels * 2 {
        return None;
    }
    // Unlike optional cache admission, preserving an existing density preview
    // is part of this comparison. Charge it before deciding to split. Keep
    // the full retained-field bound for both phases in this conservative probe.
    let reserve = capture.map_or(0, GpuDensityAssembly::edge_reservation);
    let fields = live_bytes.checked_add(reserve)?;
    let phase = |radius| {
        let p = tile_plan(width, height, radius, budget, binding, fields).ok()?;
        if p.width > 1024 || p.rows > 1024 {
            return None;
        }
        Some(tile_cost(width, height, radius, p.width, p.rows))
    };
    let a = phase(radii.0)?;
    let b = phase(radii.1)?;
    // Require at least 25% less combined expanded work and at most 50%
    // more tiles before paying for an intermediate write and another read.
    (2 * (a.expanded_pixels + b.expanded_pixels) <= 3 * base.expanded_pixels
        && 2 * (a.tiles + b.tiles) <= 3 * base.tiles)
        .then_some(reserve)
}

/// Only rebalance output-producing tiles and uncached non-spatial FilmLog
/// prefixes, never global reductions or a cached artifact's read/validation rectangles.
#[allow(clippy::too_many_arguments)]
pub(super) fn balance(
    width: u32,
    height: u32,
    halo: u32,
    budget: u32,
    binding: u64,
    uniform: TilePlan,
    capture: Option<&GpuDensityAssembly>,
    prepaid_capture: u64,
) -> Option<(TilePlan, EdgePlan)> {
    if uniform.whole || halo < 16 || tile_count(width, height, uniform) < 4 {
        return None;
    }
    let cap = u64::from(budget) * MIB;
    let old = u64::from(uniform.expanded_width) * u64::from(uniform.expanded_rows);
    let mut fixed = uniform
        .estimated_bytes
        .checked_sub(old.checked_mul(BAND_BYTES_PER_PIXEL)?)?;
    if let Some(a) = capture {
        // New splits already reserve worst-case capture for both phases.
        // A later thumbnail upgrade pays at least the new uniform peak.
        let previous = a
            .peak_reservation(uniform.width, uniform.rows)?
            .max(prepaid_capture);
        fixed = fixed.checked_add(a.edge_reservation().saturating_sub(previous))?;
    }
    if fixed < FIXED_BYTES {
        return None;
    }
    let pixels =
        (cap.checked_sub(fixed)? / BAND_BYTES_PER_PIXEL).min(binding.saturating_mul(9) / 10 / 12);
    let edge = gpu_edge::plan(width, height, halo, pixels)?;
    let base = tile_cost(width, height, halo, uniform.width, uniform.rows);
    let nx = edge.xs.len() as u64;
    let ny = edge.ys.len() as u64;
    let rows = nx * (2 * u64::from(height) + 2 * u64::from(halo) * (ny - 1));
    if edge.expanded_pixels >= base.expanded_pixels || nx * ny > base.tiles || rows > base.row_io {
        return None;
    }
    let peak = u64::from(edge.max_width) * u64::from(edge.max_height);
    let plan = TilePlan {
        width: *edge.xs.iter().max()?,
        rows: *edge.ys.iter().max()?,
        expanded_width: edge.max_width,
        expanded_rows: edge.max_height,
        estimated_bytes: fixed + peak * BAND_BYTES_PER_PIXEL,
        whole: false,
    };
    Some((plan, edge))
}

#[cfg(test)]
mod tests {
    use super::*;
    const BINDING: u64 = 128 * MIB;
    #[test]
    fn portrait_and_landscape_keep_density_and_full_halos() {
        for (w, h) in [(3888, 5184), (5184, 3888)] {
            let capture = GpuDensityAssembly::new(w, h).unwrap();
            let full = tile_plan(w, h, 308, 512, BINDING, 14_832_008).unwrap();
            let extra = split_reservation(
                w,
                h,
                308,
                (58, 252),
                full,
                512,
                BINDING,
                14_832_008,
                Some(&capture),
            )
            .unwrap();
            let suffix = tile_plan(w, h, 252, 512, BINDING, 152 + extra).unwrap();
            let (plan, edge) =
                balance(w, h, 252, 512, BINDING, suffix, Some(&capture), extra).unwrap();
            assert_eq!(edge.xs.len() * edge.ys.len(), 30);
            assert!(plan.estimated_bytes <= 512 * MIB);
            assert_eq!(
                plan.estimated_bytes,
                FIXED_BYTES
                    + extra
                    + 152
                    + u64::from(edge.max_width) * u64::from(edge.max_height) * BAND_BYTES_PER_PIXEL
            );
            assert!(edge.expanded_pixels < 46_000_000);
            let mut y = 0u32;
            let mut sampled = 0;
            for &dy in &edge.ys {
                let mut x = 0u32;
                for &dx in &edge.xs {
                    let n = capture
                        .samples_for_core(
                            x.saturating_sub(252u32),
                            y.saturating_sub(252u32),
                            x,
                            y,
                            x + dx,
                            y + dy,
                        )
                        .len();
                    sampled += n;
                    assert!(n as u64 * 56 + 16 + 192 * 256 * 48 <= extra);
                    x += dx;
                }
                assert_eq!(x, w);
                y += dy;
            }
            assert_eq!(y, h);
            assert_eq!(sampled, 192 * 256 * 4);
            let base = tile_plan(w, h, 308, 512, BINDING, 14_832_008 + extra).unwrap();
            let (low, grid) = balance(w, h, 308, 512, BINDING, base, Some(&capture), 0).unwrap();
            assert!(low.estimated_bytes <= 512 * MIB);
            assert_eq!(grid.xs.len() * grid.ys.len(), 40);
        }
    }
    #[test]
    fn no_space_or_low_overlap_keeps_single_pass() {
        assert!(!disk_fits(3888, 5184, None));
        assert!(!disk_fits(3888, 5184, Some(512 * MIB)));
        assert!(disk_fits(3888, 5184, Some(1024 * MIB)));
        let full = tile_plan(3888, 5184, 70, 512, BINDING, 0).unwrap();
        assert!(split_reservation(3888, 5184, 70, (55, 17), full, 512, BINDING, 0, None).is_none());
    }
}
