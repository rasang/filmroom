//! File-only sampler for large, unrotated final border and crop exports.
//! The caller exclusively owns a *completed* linear RGB spool and keeps a
//! read-only duplicate descriptor alive until the synchronous JNI call returns.
//! Never map a content provider, editable source, output or user supplied path.
//! Keep interpolation in f64 through the final Kotlin alpha blend.
use super::linear_spool::Spool;
use jni::{
    JNIEnv,
    objects::{JClass, JDoubleArray, JIntArray},
    sys::jboolean,
};
use rayon::prelude::*;
use std::os::fd::RawFd;

fn sample(first: &[f32], second: &[f32], x0: &[i32], fx: &[f64], fy: f64, out: &mut [f64]) -> bool {
    if first.iter().chain(second).any(|v| !v.is_finite()) {
        return false;
    }
    interpolate(first, second, x0, fx, fy, out);
    true
}

fn interpolate(first: &[f32], second: &[f32], x0: &[i32], fx: &[f64], fy: f64, out: &mut [f64]) {
    for ((dst, &column), &f) in out.chunks_exact_mut(3).zip(x0).zip(fx) {
        let x = column as usize * 3;
        let right = (x + 3).min(first.len() - 3);
        for c in 0..3 {
            let x_value = |row: &[f32]| {
                let p = row[x + c] as f64;
                if f == 0. {
                    p
                } else {
                    p * (1. - f) + (row[right + c] as f64) * f
                }
            };
            let top = x_value(first);
            dst[c] = if fy == 0. {
                top
            } else {
                top * (1. - fy) + x_value(second) * fy
            };
        }
    }
}

// Neighboring output rows normally use overlapping source pairs. Map and
// validate their union once. A jump across unused rows (a repeat or a
// large downsample) must not read or reject unrelated source pixels.
fn covered_rows(ys: &[i32], height: i32) -> Option<(usize, usize)> {
    let mut first = height;
    let mut end = 0;
    for &y in ys {
        if y < 0 {
            continue;
        }
        if end != 0 && (y > end || y + 2 < first) {
            return None;
        }
        first = first.min(y);
        end = end.max((y + 2).min(height));
    }
    (end > first).then_some((first as usize, end as usize))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_filmroom_codec_NativeCodecBridge_nativePhotoRows(
    env: JNIEnv,
    _: JClass,
    fd: RawFd,
    width: i32,
    height: i32,
    columns: JIntArray,
    fractions: JDoubleArray,
    ys: JIntArray,
    amounts: JDoubleArray,
    rows: i32,
    output: JDoubleArray,
) -> jboolean {
    let run = || -> Option<()> {
        if fd < 0
            || !(1..=30000).contains(&width)
            || !(1..=30000).contains(&height)
            || !(1..=8).contains(&rows)
        {
            return None;
        }
        let cols = env.get_array_length(&columns).ok()?;
        if !(1..=30000).contains(&cols)
            || env.get_array_length(&fractions).ok()? != cols
            || env.get_array_length(&ys).ok()? < rows
            || env.get_array_length(&amounts).ok()? < rows
            || env.get_array_length(&output).ok()? < rows * cols * 3
            || rows * width * 24 > 1024 * 1024
            || rows * cols * 24 > 768 * 1024
        {
            return None;
        }
        let file = Spool::open(fd, width as u64 * height as u64 * 12)?;
        let mut x0 = vec![0; cols as usize];
        let mut fx = vec![0.; cols as usize];
        let mut y0 = [0; 8];
        let mut fy = [0.; 8];
        let n = rows as usize;
        env.get_int_array_region(&columns, 0, &mut x0).ok()?;
        env.get_double_array_region(&fractions, 0, &mut fx).ok()?;
        env.get_int_array_region(&ys, 0, &mut y0[..n]).ok()?;
        env.get_double_array_region(&amounts, 0, &mut fy[..n])
            .ok()?;
        if x0.iter().any(|&x| !(0..width).contains(&x))
            || y0[..n].iter().any(|&y| !(-1..height).contains(&y))
            || fx.iter().chain(&fy[..n]).any(|f| !(0.0..=1.0).contains(f))
        {
            return None;
        }
        let src = width as usize * 3;
        let stride = cols as usize * 3;
        let mut values = vec![0.; n * stride];
        let span = covered_rows(&y0[..n], height);
        let base = span.map_or(0, |v| v.0);
        let shared = match span {
            Some((lo, hi)) => Some(file.band((lo * src * 4) as u64, (hi - lo) * src * 4)?),
            None => None,
        };
        let pixels = shared.as_ref().map(|band| band.samples());
        if pixels
            .as_ref()
            .is_some_and(|p| p.iter().any(|v| !v.is_finite()))
        {
            return None;
        }
        let calculate = |(i, row): (usize, &mut [f64])| {
            let y = y0[i];
            if y == -1 {
                return true;
            } // Outside the aperture.
            let len = if y == height - 1 { src } else { 2 * src };
            if let Some(pixels) = &pixels {
                let top = (y as usize - base) * src;
                let bottom = top + len - src;
                interpolate(
                    &pixels[top..top + src],
                    &pixels[bottom..bottom + src],
                    &x0,
                    &fx,
                    fy[i],
                    row,
                );
                return true;
            }
            let Some(band) = file.band(y as u64 * src as u64 * 4, len * 4) else {
                return false;
            };
            let pixels = band.samples();
            sample(&pixels[..src], &pixels[len - src..], &x0, &fx, fy[i], row)
        };
        // At most 32,768 output pixels fit in a band. Reserve worker
        // dispatch for the larger bands where interpolation covers it.
        let valid = match super::parallel::shared_pool() {
            Some((pool, _)) if n > 1 && n * (cols as usize) >= 24576 => pool.install(|| {
                values
                    .par_chunks_exact_mut(stride)
                    .enumerate()
                    .all(calculate)
            }),
            _ => values.chunks_exact_mut(stride).enumerate().all(calculate),
        };
        if !valid {
            return None;
        }
        env.set_double_array_region(&output, 0, &values).ok()?;
        Some(())
    };
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(run))
        .ok()
        .flatten()
        .is_some() as jboolean
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn groups_only_overlapping_or_adjacent_rows_and_clamps_the_bottom() {
        assert_eq!(covered_rows(&[-1, 2, 3, 3, 4, 5, -1], 6), Some((2, 6)));
        assert_eq!(covered_rows(&[5, 4, 2], 6), Some((2, 6)));
        assert_eq!(covered_rows(&[5], 6), Some((5, 6)));
        assert_eq!(covered_rows(&[0, 3], 6), None);
        assert_eq!(covered_rows(&[4, 1], 6), None);
        assert_eq!(covered_rows(&[-1, -1], 6), None);
    }

    #[test]
    fn interpolation_keeps_sub_float_precision_through_alpha() {
        let a = [-0.0, 1., 0.5, 2., 4., 9.];
        let b = [0.3, 0.9, 0., 4., 6., 17.];
        let mut out = [0.; 9];
        assert!(sample(&a, &b, &[0, 0, 1], &[0., 0.25, 0.], 0.2, &mut out));
        assert_eq!(out[1], 0.8 + 0.9f32 as f64 * 0.2);
        assert_ne!(out[1], (out[1] as f32) as f64);
        assert_eq!(out[5], (0.5 * 0.75 + 9. * 0.25) * 0.8 + 17. * 0.25 * 0.2);
        assert_eq!(out[8], 9. * 0.8 + 17. * 0.2);
        assert!(sample(&a, &a, &[0], &[0.], 0., &mut out[..3]));
        assert!(out[0].is_sign_negative());
        assert!(!sample(&a, &[f32::NAN; 6], &[0], &[0.], 0., &mut out[..3]));
    }
}
