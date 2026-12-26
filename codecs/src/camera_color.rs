//! White balance and scene-linear color for non-DNG camera RGB only.
//! Keep rawler's demosaic and camera matrix math, but join its highlight
//! desaturation continuously instead of mixing in 50% gray in a single step.

use super::{Development, Result, err, pix_finite};
use rawler::{
    imgop::{
        matrix::{multiply, multiply_row1, normalize, pseudo_inverse},
        raw::{clip_euclidean_norm_avg, clip_negative},
        xyz::SRGB_TO_XYZ_D65,
    },
    pixarray::RgbF32,
};
use rayon::prelude::*;
use std::sync::atomic::{AtomicBool, Ordering};

pub(super) fn calibrate(
    d: &Development,
    mut camera: RgbF32,
    cancel: &AtomicBool,
) -> Result<RgbF32> {
    // Camera descriptors have three calibrated channels. wb[3] is unused
    // and may be NaN. The D65 matrix and WB are constant across the strip.
    if d.matrix.len() != 9 {
        return Err(err("INVALID_COLOR_METADATA", "develop"));
    }
    let mut xyz_to_camera = [[0.; 3]; 3];
    xyz_to_camera.as_flattened_mut().copy_from_slice(&d.matrix);
    let transform = pseudo_inverse(normalize(multiply(&xyz_to_camera, &SRGB_TO_XYZ_D65)));
    let gain = d.baseline_exposure_ev.exp2();
    camera.data.par_chunks_mut(1024).try_for_each(|chunk| {
        if cancel.load(Ordering::Relaxed) {
            return Err(err("CANCELLED", "develop"));
        }
        for p in chunk {
            let balanced = [p[0] * d.wb[0], p[1] * d.wb[1], p[2] * d.wb[2]];
            let rgb = multiply_row1(&transform, &balanced);
            *p = fade_highlights(rgb).map(|v| v * gain);
        }
        Ok(())
    })?;
    pix_finite(camera)
}

#[inline]
fn luma([r, g, b]: [f32; 3]) -> f32 {
    0.2126 * r + 0.7152 * g + 0.0722 * b
}

#[inline]
pub(crate) fn fade_highlights(rgb: [f32; 3]) -> [f32; 3] {
    let p = clip_negative(&rgb);
    let peak = p[0].max(p[1]).max(p[2]);
    if peak <= 1.0 {
        return p;
    }
    let original = clip_euclidean_norm_avg(&p);
    // A shorter join can reverse brightness on saturated ramps. Keep the
    // original response exactly at the far end and for achromatic highlights.
    const END: f32 = 5.0;
    if peak >= END || (p[0] == p[1] && p[1] == p[2]) {
        return original;
    }

    // Preserve luminance at the boundary. Only the excess contributes
    // half its RMS as neutral light. Increasing one channel cannot darken
    // this base, even when the other two are already near white.
    let base = p.map(|v| v.min(1.0));
    let excess = p.map(|v| (v - 1.0).max(0.0));
    let y = luma(base) + 0.5 * (excess.iter().map(|v| v * v).sum::<f32>() / 3.0).sqrt();

    // Scale all differences by the same factor to preserve hue. The
    // normalized chroma starts at full strength and tends to rawler's 1/2.
    let hue = p.map(|v| v / peak);
    let neutral = luma(hue);
    let chroma = 0.5 + 1.0 / (1.0 + peak);
    let t = (peak - 1.0) / (END - 1.0);
    let blend = t * t * (3.0 - 2.0 * t);
    std::array::from_fn(|c| {
        let start = y + chroma * (hue[c] - neutral);
        start + blend * (original[c] - start)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unchanged_shadows_neutrals_and_far_highlights() {
        for p in [
            [-0.1, 0.01, 0.02],
            [0., 0., 0.],
            [0.012, 0.0005, 0.],
            [0.18, 0.36, 0.07],
            [1., 0.1, 0.1],
            [1.0001; 3],
            [2.5; 3],
            [5., 1., 0.1],
            [0., 8., 2.5],
        ] {
            assert_eq!(fade_highlights(p), clip_euclidean_norm_avg(&p));
        }
    }

    #[test]
    fn preserves_partial_fade_in_the_transition() {
        // Fixed references independent of the full-frame strip oracle.
        for (rgb, expected) in [
            ([2., 0., 0.], [1.1449275, 0.3636775, 0.3636775]),
            ([0.36, 1.9, 0.64], [0.6098349, 1.2585093, 0.7277757]),
            ([2., 1.8, 0.1], [1.3989346, 1.3208096, 0.65674704]),
        ] {
            for (v, target) in fade_highlights(rgb).into_iter().zip(expected) {
                assert!((v - target).abs() < 1e-6, "{rgb:?} {v} vs {target}");
            }
        }
    }

    #[test]
    fn saturated_colors_cross_white_continuously_and_still_fade() {
        for color in [
            [1., 0., 0.],
            [0., 1., 0.],
            [0., 0., 1.],
            [1., 0.1, 0.1],
            [1., 0.47, 0.08],
            [1., 0., 1.],
            [0.98, 1., 0.99],
        ] {
            let near = fade_highlights(color.map(|v| v * 1.0001));
            for c in 0..3 {
                assert!((near[c] - color[c]).abs() < 0.0002, "{near:?}");
            }
            let mut prev = color;
            let initial_span = 1. - color.into_iter().fold(1., f32::min);
            let mut prev_span = initial_span;
            let mut prev_sat = initial_span;
            for i in 1..=6000 {
                let peak = 1.0 + i as f32 / 1000.;
                let got = fade_highlights(color.map(|v| v * peak));
                let max = got.into_iter().fold(0., f32::max);
                let min = got.into_iter().fold(max, f32::min);
                let span = max - min;
                for c in 0..3 {
                    assert!(got[c] >= prev[c] && got[c].is_finite(), "{prev:?} -> {got:?}");
                    // Channel differences share one multiplier. No hue rotation.
                    let scale = span / initial_span;
                    assert!((max - got[c] - scale * (1. - color[c])).abs() < 2e-6);
                }
                assert!(span <= prev_span + 1e-6 && span / max <= prev_sat + 2e-7);
                prev = got;
                prev_span = span;
                prev_sat = span / max;
            }
            assert!(prev_sat < initial_span * 0.25);
        }
    }

    #[test]
    fn increasing_one_channel_does_not_reverse_luminance() {
        for [a, b] in [[1., 1.], [2.8, 1.], [1., 2.8], [0.12, 0.23], [0., 0.]] {
            for channel in 0..3 {
                let mut last = 0.;
                for n in 0..=6000 {
                    let mut p = [a, b, n as f32 / 1000.];
                    p.rotate_left(channel);
                    let y = luma(fade_highlights(p));
                    assert!(y >= last - 1e-6, "{p:?} {last} -> {y}");
                    last = y;
                }
            }
        }
    }
}
