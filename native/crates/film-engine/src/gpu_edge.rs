//! A rectangular grid can give the two outer cores more pixels. They need
//! only one halo on this axis, while every interior core needs two.

const MAX_CORE: u32 = 1024;
const MAX_SIDE: u32 = 40_000;

#[derive(Debug)]
pub(super) struct EdgePlan {
    /// Unpadded core sizes, in increasing image-coordinate order.
    pub xs: Vec<u32>,
    pub ys: Vec<u32>,
    pub expanded_pixels: u64,
    /// Largest expanded tile, including all in-image halo samples.
    pub max_width: u32,
    pub max_height: u32,
}

// For a given maximum expanded size, take the fewest possible cores.
// Both ends of a split axis must cover at least one full halo, so only
// the first and last tiles encounter the image boundary on that axis.
fn count(length: u32, halo: u32, limit: u32) -> Option<u32> {
    if length <= MAX_CORE && length <= limit {
        return Some(1);
    }
    if length < 2 * halo || limit <= 2 * halo {
        return None;
    }
    let edge = MAX_CORE.min(limit - halo);
    let inner = MAX_CORE.min(limit - 2 * halo);
    Some(2 + length.saturating_sub(2 * edge).div_ceil(inner))
}

// Equalize expanded dimensions, then distribute any rounding remainder.
// If the outside cores reach MAX_CORE, share the rest among interior cores.
fn partition(length: u32, halo: u32, count: u32) -> (Vec<u32>, u32) {
    if count == 1 {
        return (vec![length], length);
    }
    let free = length - 2 * halo;
    let capped = count > 2 && free / count + halo >= MAX_CORE;
    let (pixels, slots) = if capped {
        (length - 2 * MAX_CORE, count - 2)
    } else {
        (free, count)
    };
    let mut cores = Vec::with_capacity(count as usize);
    let mut peak = 0;
    for i in 0..count {
        let outside = i == 0 || i == count - 1;
        let core = if outside && capped {
            MAX_CORE
        } else {
            let index = if capped { i - 1 } else { i };
            pixels / slots + u32::from(index < pixels % slots) + if outside { halo } else { 0 }
        };
        debug_assert!((1..=MAX_CORE).contains(&core));
        peak = peak.max(core + if outside { halo } else { 2 * halo });
        cores.push(core);
    }
    (cores, peak)
}

/// max_pixels is the caller's *expanded* capacity after memory reservations
/// and device limits. The caller still compares against its uniform plan.
pub(super) fn plan(width: u32, height: u32, halo: u32, max_pixels: u64) -> Option<EdgePlan> {
    if !(1..=MAX_SIDE).contains(&width)
        || !(1..=MAX_SIDE).contains(&height)
        || !(1..=MAX_CORE).contains(&halo)
        || u64::from(width) * u64::from(height) <= max_pixels
    {
        return None;
    }
    let pad = 2 * halo;
    let min_width = width.min(pad + 1);
    let min_height = height.min(pad + 1);
    if u64::from(min_width) * u64::from(min_height) > max_pixels {
        return None;
    }
    let expanded = |n: u32, tiles: u32| u64::from(n) + u64::from(pad) * u64::from(tiles - 1);
    let mut best = None;
    // At most MAX_CORE candidates. For a fixed column count only the
    // first (smallest) width is useful, as it gives the largest row budget.
    let mut last_columns = None;
    for ew in min_width..=width.min(MAX_CORE + pad) {
        let Some(nx) = count(width, halo, ew) else {
            continue;
        };
        if last_columns == Some(nx) {
            continue;
        }
        last_columns = Some(nx);
        let eh = (max_pixels / u64::from(ew)).min(u64::from(height)) as u32;
        let Some(ny) = count(height, halo, eh) else {
            break;
        };
        let sy = expanded(height, ny);
        // Same order as gpu_export: expanded pixels, row I/O, tile count.
        let cost = (
            expanded(width, nx) * sy,
            u64::from(nx) * (sy + u64::from(height)),
            u64::from(nx) * u64::from(ny),
            nx,
            ny,
        );
        if best.is_none_or(|current| cost < current) {
            best = Some(cost);
        }
        if nx == width.div_ceil(MAX_CORE) && ny == height.div_ceil(MAX_CORE) {
            break;
        }
    }
    let (expanded_pixels, _, _, nx, ny) = best?;
    let (xs, max_width) = partition(width, halo, nx);
    let (ys, max_height) = partition(height, halo, ny);
    if u64::from(max_width) * u64::from(max_height) > max_pixels {
        return None;
    }
    Some(EdgePlan {
        xs,
        ys,
        expanded_pixels,
        max_width,
        max_height,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    // Replay the renderer's clipped rectangles independently of the planner.
    fn check_axis(n: u32, halo: u32, cores: &[u32], peak: u32) -> u64 {
        let (mut at, mut max, mut total) = (0u32, 0, 0u64);
        for &size in cores {
            assert!((1..=MAX_CORE).contains(&size));
            let left = at.saturating_sub(halo);
            at += size;
            let right = (at + halo).min(n);
            max = max.max(right - left);
            total += u64::from(right - left);
        }
        assert_eq!(at, n);
        assert_eq!(peak, max);
        total
    }

    fn check(w: u32, h: u32, halo: u32, cap: u64, p: &EdgePlan) {
        let x = check_axis(w, halo, &p.xs, p.max_width);
        let y = check_axis(h, halo, &p.ys, p.max_height);
        assert_eq!(x * y, p.expanded_pixels);
        assert!(u64::from(p.max_width) * u64::from(p.max_height) <= cap);
    }

    #[test]
    fn portrait_full_and_film_log_suffix() {
        for (halo, retained, shape, expanded) in [
            (308, 14_832_008, (5, 8), 60_318_592),
            (252, 152, (5, 6), 45_484_416),
        ] {
            let cap = ((512 - 96 - 6) * 1024 * 1024 - retained) / 272;
            let p = plan(3888, 5184, halo, cap).unwrap();
            check(3888, 5184, halo, cap, &p);
            assert_eq!((p.xs.len(), p.ys.len()), shape);
            assert_eq!(p.expanded_pixels, expanded);
        }
    }

    #[test]
    fn capacity_and_clipping_in_both_orientations() {
        for (w, h) in [
            (1, 4097),
            (389, 2048),
            (1023, 1025),
            (4099, 5159),
            (40_000, 39_999),
        ] {
            for (x, y) in [(w, h), (h, w)] {
                for halo in [1, 5, 73, 252, 308, 512, 777, 1023, 1024] {
                    for cap in [16_384, 390_000, 1_500_000, 4_200_000] {
                        if let Some(p) = plan(x, y, halo, cap) {
                            check(x, y, halo, cap, &p);
                        }
                    }
                }
            }
        }
        let strip = plan(31, 8001, 100, 31 * 700).unwrap();
        assert_eq!(strip.xs, [31]);
        check(31, 8001, 100, 31 * 700, &strip);
    }

    #[test]
    fn rejects_invalid_whole_or_unaffordable_shapes() {
        for (w, h, r, cap) in [
            (0, 100, 1, 50),
            (100, 40_001, 1, 50),
            (1024, 1024, 0, 30),
            (4000, 5100, u32::MAX, 1234),
            (100, 200, 10, 20_000),
            (4000, 5000, 308, 617 * 617 - 1),
            (38, 1000, 100, 0),
        ] {
            assert!(plan(w, h, r, cap).is_none());
        }
    }
}
