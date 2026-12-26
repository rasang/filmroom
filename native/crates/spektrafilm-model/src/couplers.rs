// DIR (Development Inhibitor Release) coupler model.
// Handles same-layer and inter-layer inhibition with spatial diffusion.

use spektrafilm_gpu::ComputeBackend;
use spektrafilm_math::image::ImageBuf;
use spektrafilm_math::precision::{from_f32, from_f64};
use rayon::prelude::*;

use crate::density_curves::normalize_density_curves;

/// DIR couplers matrix [3][3]. Row = donor layer, Column = receiver layer.
pub fn compute_dir_couplers_matrix(
    gamma_samelayer: [f64; 3],
    gamma_r_to_gb: [f64; 2],
    gamma_g_to_rb: [f64; 2],
    gamma_b_to_rg: [f64; 2],
    inhibition_samelayer: f64,
    inhibition_interlayer: f64,
) -> [[f64; 3]; 3] {
    let mut m = [[0.0f64; 3]; 3];
    m[0][0] = gamma_samelayer[0] * inhibition_samelayer;
    m[1][1] = gamma_samelayer[1] * inhibition_samelayer;
    m[2][2] = gamma_samelayer[2] * inhibition_samelayer;
    m[0][1] = gamma_r_to_gb[0] * inhibition_interlayer;
    m[0][2] = gamma_r_to_gb[1] * inhibition_interlayer;
    m[1][0] = gamma_g_to_rb[0] * inhibition_interlayer;
    m[1][2] = gamma_g_to_rb[1] * inhibition_interlayer;
    m[2][0] = gamma_b_to_rg[0] * inhibition_interlayer;
    m[2][1] = gamma_b_to_rg[1] * inhibition_interlayer;
    m
}

/// Apply exposure correction from DIR couplers.
///
/// density_cmy contributes inhibitor to other layers through the couplers matrix.
/// The inhibitor diffuses spatially (Gaussian + exponential tail).
#[allow(clippy::too_many_arguments)]
pub fn compute_exposure_correction(
    log_raw: &ImageBuf,
    density_cmy: &ImageBuf,
    density_max: [f64; 3],
    couplers_matrix: &[[f64; 3]; 3],
    diffusion_size_pixel: f32,
    diffusion_tail_pixel: f32,
    diffusion_tail_weight: f64,
    positive: bool,
    backend: &dyn ComputeBackend,
) -> ImageBuf {
    let mut density_silver = density_cmy.clone();

    if positive {
        let dmax = [
            from_f64(density_max[0]),
            from_f64(density_max[1]),
            from_f64(density_max[2]),
        ];
        density_silver.par_pixels_mut().for_each(|px| {
            for c in 0..3 {
                px[c] = dmax[c] - px[c];
            }
        });
    }

    // log_raw_correction = einsum('ijk, km->ijm', density_silver, couplers_matrix)
    let cm: [[spektrafilm_math::precision::Scalar; 3]; 3] = [
        [
            from_f64(couplers_matrix[0][0]),
            from_f64(couplers_matrix[0][1]),
            from_f64(couplers_matrix[0][2]),
        ],
        [
            from_f64(couplers_matrix[1][0]),
            from_f64(couplers_matrix[1][1]),
            from_f64(couplers_matrix[1][2]),
        ],
        [
            from_f64(couplers_matrix[2][0]),
            from_f64(couplers_matrix[2][1]),
            from_f64(couplers_matrix[2][2]),
        ],
    ];
    let mut correction = ImageBuf::new(log_raw.width, log_raw.height);
    correction
        .data
        .par_chunks_exact_mut(3)
        .zip(density_silver.data.par_chunks_exact(3))
        .for_each(|(out, px)| {
            for m in 0..3 {
                out[m] = px[0] * cm[0][m] + px[1] * cm[1][m] + px[2] * cm[2][m];
            }
        });

    if diffusion_size_pixel > 0.0 {
        // Python: `(1 - w) * fast_gaussian_filter(corr, σ_size)
        //         + w * fast_exponential_filter(corr, σ_tail)`.
        // The tail kernel is EXPONENTIAL (3-Gaussian mixture), not
        // another Gaussian — using two Gaussians here was a structural
        // diff vs Python.
        use spektrafilm_math::gaussian::{exponential_filter_channel, gaussian_blur_channel};
        let w_img = correction.width;
        let h_img = correction.height;
        let n_pix = (w_img as usize) * (h_img as usize);
        let w = from_f64(diffusion_tail_weight);
        let one = from_f64(1.0);
        let mut blended_channels: [Vec<spektrafilm_math::precision::Scalar>; 3] =
            [vec![one; n_pix], vec![one; n_pix], vec![one; n_pix]];
        for c in 0..3 {
            let ch = correction.extract_channel(c);
            let g = gaussian_blur_channel(&ch, w_img, h_img, diffusion_size_pixel);
            let t = exponential_filter_channel(&ch, w_img, h_img, diffusion_tail_pixel);
            for i in 0..n_pix {
                blended_channels[c][i] = (one - w) * g[i] + w * t[i];
            }
        }
        for c in 0..3 {
            correction.write_channel(c, &blended_channels[c]);
        }
    }

    let mut result = log_raw.clone();
    result.data.par_iter_mut().zip(correction.data.par_iter()).for_each(|(r, c)| {
        *r -= c;
    });
    result
}

/// The inverse curve and per-pixel correction must use the same inhibitor
/// strength across previews, tiled GPU renders and streamed CPU exports.
pub struct PreparedDir {
    pub matrix: [[f64; 3]; 3],
    pub curves: Vec<[f64; 3]>,
    pub density_max: [f32; 3],
}

pub fn prepare_dir(
    log_exposure: &[f32],
    density_curves: &[[f32; 3]],
    mut matrix: [[f64; 3]; 3],
    amount: f64,
    positive: bool,
    gamma: f32,
) -> PreparedDir {
    let norm = normalize_density_curves(density_curves);
    let density_max = crate::density_curves::max_density(&norm);
    // The inverse lookup requires E - silver(E) * M to increase strictly.
    // Donor layers may reach their steepest slopes at different exposures
    // (e.g. coloured light), so bound each donor independently. On reversal
    // film silver = max_density - density.
    let mut peak = [0.0_f64; 3];
    for (e, d) in log_exposure.windows(2).zip(norm.windows(2)) {
        let step = f64::from(e[1]) - f64::from(e[0]);
        for c in 0..3 {
            let delta = f64::from(d[1][c]) - f64::from(d[0][c]);
            let slope = if positive { -delta } else { delta } / step;
            peak[c] = peak[c].max(slope);
        }
    }
    for row in &mut matrix {
        for v in row {
            *v *= amount;
        }
    }
    // Pixels use E / gamma, whereas the inverse lookup uses E. Protect
    // both axes and leave 10% of each interval to avoid near-singular
    // interpolation in f32. Scale all coefficients together to keep ratios.
    const MAX_SLOPE: f64 = 0.90;
    let mut worst = 0.0_f64;
    for c in 0..3 {
        let slope = peak[0] * matrix[0][c] + peak[1] * matrix[1][c] + peak[2] * matrix[2][c];
        worst = worst.max(slope);
    }
    worst *= f64::from(gamma).max(1.0);
    if worst > MAX_SLOPE {
        let scale = MAX_SLOPE / worst;
        for row in &mut matrix {
            for v in row {
                *v *= scale;
            }
        }
    }
    let curves = compute_curves_before_dir(
        &norm,
        log_exposure,
        &matrix.map(|row| row.map(|v| v as f32)),
        positive,
    );
    PreparedDir {
        matrix,
        curves: curves.into_iter().map(|row| row.map(f64::from)).collect(),
        density_max,
    }
}

/// Full DIR coupler density correction pipeline.
///
/// Port of Python `apply_density_correction_dir_couplers`.
#[allow(clippy::too_many_arguments)]
pub fn apply_density_correction(
    density_cmy: &ImageBuf,
    log_raw: &ImageBuf,
    pixel_size_um: f32,
    log_exposure: &[f32],
    density_curves: &[[f32; 3]],
    couplers_matrix: &[[f64; 3]; 3],
    amount: f64,
    diffusion_size_um: f64,
    diffusion_tail_um: f64,
    diffusion_tail_weight: f64,
    positive: bool,
    gamma_factor: f32,
    backend: &dyn ComputeBackend,
) -> ImageBuf {
    let dir = prepare_dir(
        log_exposure, density_curves, *couplers_matrix, amount, positive, gamma_factor,
    );
    let diffusion_size_px = (diffusion_size_um / pixel_size_um as f64) as f32;
    let diffusion_tail_px = (diffusion_tail_um / pixel_size_um as f64) as f32;

    let log_raw_corrected = compute_exposure_correction(
        log_raw,
        density_cmy,
        dir.density_max.map(f64::from),
        &dir.matrix,
        diffusion_size_px,
        diffusion_tail_px,
        diffusion_tail_weight,
        positive,
        backend,
    );

    let log_exposure_f64: Vec<f64> = log_exposure.iter().map(|&v| v as f64).collect();
    backend.density_curve_interp(
        &log_raw_corrected,
        &log_exposure_f64,
        &dir.curves,
        gamma_factor as f64,
    )
}

/// Compute density curves before DIR coupler effects.
pub fn compute_curves_before_dir(
    density_curves: &[[f32; 3]],
    log_exposure: &[f32],
    couplers_matrix: &[[f32; 3]; 3],
    positive: bool,
) -> Vec<[f32; 3]> {
    let k = density_curves.len();
    let mut dc_silver = density_curves.to_vec();

    if positive {
        let max_d = crate::density_curves::max_density(density_curves);
        for row in &mut dc_silver {
            for c in 0..3 {
                row[c] = max_d[c] - row[c];
            }
        }
    }

    // couplers_amount = dc_silver @ couplers_matrix
    let mut couplers_amount = vec![[0.0f32; 3]; k];
    for j in 0..k {
        for m in 0..3 {
            couplers_amount[j][m] = dc_silver[j][0] * couplers_matrix[0][m]
                + dc_silver[j][1] * couplers_matrix[1][m]
                + dc_silver[j][2] * couplers_matrix[2][m];
        }
    }

    // log_exposure_0 = log_exposure - couplers_amount
    // Then re-interpolate density curves on the shifted axis
    let mut corrected = vec![[0.0f32; 3]; k];
    for c in 0..3 {
        let le_shifted: Vec<f32> = (0..k)
            .map(|j| log_exposure[j] - couplers_amount[j][c])
            .collect();
        let dc_col: Vec<f32> = density_curves.iter().map(|row| row[c]).collect();
        for j in 0..k {
            corrected[j][c] =
                spektrafilm_math::interp::interp_1d(&le_shifted, &dc_col, log_exposure[j]);
        }
    }

    corrected
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn safe_amounts_match_the_original_curve_exactly() {
        let axis = [-1., 0., 1.];
        let curves = [[0.; 3], [0.5; 3], [1.; 3]];
        for amount in [0., 1., 2.] {
            let dir = prepare_dir(&axis, &curves, [[0.25; 3]; 3], amount, false, 1.);
            let expected = [[0.25 * amount; 3]; 3];
            assert_eq!(dir.matrix, expected);
            let narrow = expected.map(|row| row.map(|v| v as f32));
            let original = compute_curves_before_dir(&curves, &axis, &narrow, false);
            for (old, new) in original.iter().zip(dir.curves) {
                assert_eq!(old.map(f64::from), new);
            }
        }
    }

    #[test]
    fn strong_dir_keeps_both_exposure_axes_increasing() {
        let axis = [-1., -0.5, 0., 0.5];
        // Three donors peak in different intervals. A coloured ramp can
        // reach all three peaks simultaneously, unlike a neutral one.
        let rising = [[0.; 3], [1., 0., 0.], [1., 1., 0.], [1.; 3]];
        let matrix = [[0.3, 0.2, 0.1], [0.2, 0.3, 0.1], [0.1, 0.1, 0.3]];
        for positive in [false, true] {
            let curves = rising.map(|r| r.map(|v| if positive { 1. - v } else { v }));
            for gamma in [0.5, 1., 2.] {
                let dir = prepare_dir(&axis, &curves, matrix, 4., positive, gamma);
                let scale = dir.matrix[0][0] / matrix[0][0];
                assert!(scale > 0. && scale < 4.);
                for c in 0..3 {
                    for k in 0..3 {
                        assert!((dir.matrix[k][c] - matrix[k][c] * scale).abs() < 1e-12);
                    }
                    let combined: f32 = dir.matrix.iter().map(|row| row[c] as f32).sum();
                    assert!(combined < 0.5 && combined < 0.5 / gamma);
                    let shifted = (0..axis.len()).map(|i| {
                        axis[i] - (0..3).map(|k| rising[i][k] * dir.matrix[k][c] as f32).sum::<f32>()
                    }).collect::<Vec<_>>();
                    assert!(shifted.windows(2).all(|p| p[1] > p[0]));
                    assert!(dir.curves.windows(2).all(|p|
                        if positive { p[1][c] <= p[0][c] } else { p[1][c] >= p[0][c] }));
                }
            }
        }
    }
}
