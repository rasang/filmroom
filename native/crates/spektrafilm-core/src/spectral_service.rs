// Android portable build: use upstream pure Rust matrix reductions on all targets.
// Native BLAS branches are disabled; original implementation retained for audit.
/// Spectral upsampling service: loads the Hanatos2025 spectra LUT and computes
/// the TC LUT for a given film stock's sensitivity.
///
/// Port of Python `compute_hanatos2025_tc_lut` and `_load_hanatos2025_spectra_lut`.
use std::path::Path;

use spektrafilm_math::npy;
use spektrafilm_math::spectral::{self, N_WAVELENGTHS, TcLut};

// Pull in BLAS for the spectra→tc_lut contraction (matches Python's
// opt_einsum + numpy summation pattern bit-for-bit on macOS Accelerate).
#[cfg(any())]
#[allow(unused_imports)]
use blas_src as _;

#[allow(dead_code)]
fn dgemm_no_transpose(a: &[f64], b: &[f64], c: &mut [f64], m: usize, n: usize, k: usize, checkpoint: &mut dyn FnMut() -> bool) -> Result<(), String> {
    assert_eq!(a.len(), m * k, "dgemm_no_transpose: a.len() != m*k");
    assert_eq!(b.len(), k * n, "dgemm_no_transpose: b.len() != k*n");
    assert_eq!(c.len(), m * n, "dgemm_no_transpose: c.len() != m*n");

    #[cfg(any())]
    unsafe {
        cblas::dgemm(
            cblas::Layout::RowMajor,
            cblas::Transpose::None,
            cblas::Transpose::None,
            m as i32,
            n as i32,
            k as i32,
            1.0,
            a,
            k as i32,
            b,
            n as i32,
            0.0,
            c,
            n as i32,
        );
    }

    #[cfg(not(any()))]
    {
        for row in 0..m {
            if row % 64 == 0 && !checkpoint() { return Err("Spectral preparation cancelled".into()); }
            for col in 0..n {
                let mut sum = 0.0f64;
                for kk in 0..k {
                    sum += a[row * k + kk] * b[kk * n + col];
                }
                c[row * n + col] = sum;
            }
        }
    }
    Ok(())
}

/// Load the spectra LUT from the .npy file.
/// Shape: (size, size, 81) — maps tc coordinates → 81-wavelength spectra.
pub fn load_spectra_lut(data_dir: &Path) -> Result<SpectraLut, String> {
    let path = data_dir
        .join("luts")
        .join("spectral_upsampling")
        .join("irradiance_xy_tc.npy");

    let file = std::fs::File::open(&path)
        .map_err(|e| format!("opening spectra LUT {}: {e}", path.display()))?;
    let reader = std::io::BufReader::new(file);

    let (shape, data) =
        npy::load_npy_f32(reader).map_err(|e| format!("loading spectra LUT: {e}"))?;

    if shape.len() != 3 || shape[2] != N_WAVELENGTHS {
        return Err(format!(
            "spectra LUT shape mismatch: expected (N, N, {N_WAVELENGTHS}), got {shape:?}"
        ));
    }
    if shape[0] != shape[1] {
        return Err(format!(
            "spectra LUT must be square, got {}x{}",
            shape[0], shape[1]
        ));
    }

    Ok(SpectraLut {
        size: shape[0],
        n_wavelengths: shape[2],
        data,
    })
}

/// Load the arctic2026alpha02 effective-reflectance LUT.
///
/// Shape: (size, size, 81). The table is a D65-recovered unit-bright
/// reflectance surface in triangular coordinates. At render time we relight it
/// by the film reference illuminant before integrating against film
/// sensitivity.
pub fn load_arctic2026alpha02_lut(data_dir: &Path) -> Result<SpectraLut, String> {
    let path = data_dir
        .join("luts")
        .join("spectral_upsampling")
        .join("arctic2026alpha02")
        .join("reflectance_xy_tc.npy");

    let file = std::fs::File::open(&path)
        .map_err(|e| format!("opening arctic2026alpha02 LUT {}: {e}", path.display()))?;
    let reader = std::io::BufReader::new(file);

    let (shape, data) =
        npy::load_npy_f32(reader).map_err(|e| format!("loading arctic2026alpha02 LUT: {e}"))?;

    if shape.len() != 3 || shape[2] != N_WAVELENGTHS {
        return Err(format!(
            "arctic2026alpha02 LUT shape mismatch: expected (N, N, {N_WAVELENGTHS}), got {shape:?}"
        ));
    }
    if shape[0] != shape[1] {
        return Err(format!(
            "arctic2026alpha02 LUT must be square, got {}x{}",
            shape[0], shape[1]
        ));
    }

    Ok(SpectraLut {
        size: shape[0],
        n_wavelengths: shape[2],
        data,
    })
}

pub struct SpectraLut {
    pub size: usize,
    pub n_wavelengths: usize,
    /// Flat: [size * size * n_wavelengths]
    pub data: Vec<f32>,
}

impl SpectraLut {
    /// Get spectrum at grid position (i, j). Returns slice of n_wavelengths.
    pub fn spectrum(&self, i: usize, j: usize) -> &[f32] {
        let start = (i * self.size + j) * self.n_wavelengths;
        &self.data[start..start + self.n_wavelengths]
    }
}

/// Compute the TC LUT for a given film stock.
///
/// Port of Python `compute_hanatos2025_tc_lut`:
///   tc_lut[i][j][c] = sum_wl( spectra_lut[i][j][wl] * sensitivity[wl][c] )
///
/// The result maps tc coordinates → per-channel film raw exposure,
/// normalized so that the reference illuminant midgray produces balanced
/// exposure on the green channel (matching Python's `raw / raw_midgray[1]`).
pub fn compute_tc_lut(spectra_lut: &SpectraLut, sensitivity: &[[f64; 3]]) -> TcLut {
    compute_tc_lut_controlled(spectra_lut, sensitivity, &mut || true).expect("unconditional spectral preparation")
}

pub fn compute_tc_lut_controlled(spectra_lut: &SpectraLut, sensitivity: &[[f64; 3]], checkpoint: &mut dyn FnMut() -> bool) -> Result<TcLut, String> {
    let size = spectra_lut.size;
    let n_wl = spectra_lut.n_wavelengths.min(sensitivity.len());
    let channels = 3;

    let mut data = vec![0.0f64; size * size * channels];

    // Parallelize independent rows only. A wavelength reduction stays
    // scalar, in source order, including on the no-window path.
    // Picker and export jobs already run under their own worker limit.
    let bands = if rayon::current_thread_index().is_some() {
        spektrafilm_gpu::PreviewBands::default()
    } else {
        spektrafilm_gpu::PreviewBands::for_pixels(data.len().saturating_mul(n_wl))
    };
    let rows = if bands.stripes() > 1 { 8 } else { 1 };
    let wave = rows * bands.stripes().max(1);
    for (k, chunk) in data.chunks_mut(wave * size.max(1) * channels).enumerate() {
        for _ in 0..chunk.len() / (size * channels) {
            if !checkpoint() { return Err("Spectral preparation cancelled".into()); }
        }
        let items = chunk.chunks_mut(rows * size * channels).enumerate().collect();
        bands.run_many(items, |(stripe, out)| {
            for (pixel, dst) in out.chunks_exact_mut(channels).enumerate() {
                let i = k * wave + stripe * rows + pixel / size;
                let spectrum = spectra_lut.spectrum(i, pixel % size);
                for wl in 0..n_wl {
                    for c in 0..3 {
                        dst[c] += spectrum[wl] as f64 * sensitivity[wl][c];
                    }
                }
            }
        });
    }

    Ok(TcLut {
        size,
        channels,
        data,
    })
}

/// Build a TC→film-raw LUT from an effective-reflectance surface by relighting
/// each reflectance with the film/reference illuminant first:
///
/// `raw[i,j,c] = sum_wl reflectance[i,j,wl] * illuminant[wl] * sensitivity[wl,c]`
pub fn compute_reflectance_tc_lut(reflectance_lut: &SpectraLut,
    sensitivity: &[[f64; 3]],
    illuminant: &[f64],) -> TcLut {
    compute_reflectance_tc_lut_controlled(reflectance_lut, sensitivity, illuminant, &mut || true).expect("unconditional spectral preparation")
}

pub fn compute_reflectance_tc_lut_controlled(
    reflectance_lut: &SpectraLut,
    sensitivity: &[[f64; 3]],
    illuminant: &[f64],
    checkpoint: &mut dyn FnMut() -> bool) -> Result<TcLut, String> {
    let size = reflectance_lut.size;
    let n_wl = reflectance_lut
        .n_wavelengths
        .min(sensitivity.len())
        .min(illuminant.len());
    let channels = 3;
    let mut data = vec![0.0f64; size * size * channels];

    for i in 0..size {
        if !checkpoint() { return Err("Spectral preparation cancelled".into()); }
        for j in 0..size {
            let spectrum = reflectance_lut.spectrum(i, j);
            let mut raw = [0.0f64; 3];
            for wl in 0..n_wl {
                let lit = spectrum[wl] as f64 * illuminant[wl];
                for c in 0..3 {
                    raw[c] += lit * sensitivity[wl][c];
                }
            }
            let base = (i * size + j) * channels;
            data[base] = raw[0];
            data[base + 1] = raw[1];
            data[base + 2] = raw[2];
        }
    }

    Ok(TcLut {
        size,
        channels,
        data,
    })
}

/// Compute the TC LUT with spectral bandpass window (erf4 model).
///
/// The window models the camera's UV/IR sensitivity cutoff. It's applied
/// to the sensitivity before integration, with normalization to preserve
/// white balance.
///
/// `window_params`: (c_uv, sigma_uv, c_ir, sigma_ir) — erf4 bandpass parameters.
/// `illuminant`: reference illuminant SPD for normalization (f64 to
/// match Python parity — f32 illuminants drop ~7 decimal places per
/// sample, accumulating ~1e-9 error per LUT cell).
pub fn compute_tc_lut_with_window(spectra_lut: &SpectraLut,
    sensitivity: &[[f64; 3]],
    window_params: &[f64],
    illuminant: &[f64],) -> TcLut {
    compute_tc_lut_with_window_controlled(spectra_lut, sensitivity, window_params, illuminant, &mut || true).expect("unconditional spectral preparation")
}

pub fn compute_tc_lut_with_window_controlled(
    spectra_lut: &SpectraLut,
    sensitivity: &[[f64; 3]],
    window_params: &[f64],
    illuminant: &[f64],
    checkpoint: &mut dyn FnMut() -> bool) -> Result<TcLut, String> {
    let n_wl = spectra_lut
        .n_wavelengths
        .min(sensitivity.len())
        .min(N_WAVELENGTHS);

    // Compute erf4 bandpass window in f64
    let window = if window_params.len() >= 4 {
        eval_erf4_bandpass(window_params)
    } else {
        vec![[1.0f64; 3]; N_WAVELENGTHS]
    };

    // Window normalization — Python:
    //   norm_num = np.sum(sens * illuminant[:, None] * window, axis=0)
    //   norm_den = np.sum(sens * illuminant[:, None], axis=0)
    //   normalization = norm_num / norm_den
    //   window /= normalization
    // Multiplication order per cell: `(sens * illuminant) * window`
    // — left-to-right. The 81-wavelength reduction in numpy uses
    // pairwise summation; for 81 elements that's recursive halving.
    // We replicate it via `pairwise_sum_f64`.
    let mut num_per_wl = [
        Vec::<f64>::with_capacity(n_wl),
        Vec::with_capacity(n_wl),
        Vec::with_capacity(n_wl),
    ];
    let mut den_per_wl = [
        Vec::<f64>::with_capacity(n_wl),
        Vec::with_capacity(n_wl),
        Vec::with_capacity(n_wl),
    ];
    for wl in 0..n_wl {
        for c in 0..3 {
            let si = sensitivity[wl][c] * illuminant[wl];
            num_per_wl[c].push(si * window[wl][c]);
            den_per_wl[c].push(si);
        }
    }
    let mut window_normalized = window.clone();
    for c in 0..3 {
        let num_c = pairwise_sum_f64(&num_per_wl[c]);
        let den_c = pairwise_sum_f64(&den_per_wl[c]);
        if num_c > 1e-10 && den_c > 1e-10 {
            let normalization_c = num_c / den_c;
            for wl in 0..n_wl {
                window_normalized[wl][c] = window[wl][c] / normalization_c;
            }
        }
    }

    let size = spectra_lut.size;
    let channels = 3;
    let n_pix = size * size;
    // Build sens*window as (n_wl × 3) row-major.
    let mut sw = vec![[0.0f64; 3]; n_wl];
    for wl in 0..n_wl {
        sw[wl] = [
            sensitivity[wl][0] * window_normalized[wl][0],
            sensitivity[wl][1] * window_normalized[wl][1],
            sensitivity[wl][2] * window_normalized[wl][2],
        ];
    }
    let mut data = vec![0.0f64; n_pix * channels];
    let stride = spectra_lut.n_wavelengths;
    let src_all = &spectra_lut.data;
    let contract_chunk = |start_pix: usize, dst: &mut [f64]| {
        let count = dst.len() / channels;
        for local in 0..count {
            let src = &src_all[(start_pix + local) * stride..(start_pix + local) * stride + n_wl];
            let (mut s0, mut s1, mut s2) = (0.0f64, 0.0f64, 0.0f64);
            for (s, w) in src.iter().zip(&sw) {
                let sf = *s as f64;
                s0 += sf * w[0];
                s1 += sf * w[1];
                s2 += sf * w[2];
            }
            let base = local * channels;
            dst[base] = s0;
            dst[base + 1] = s1;
            dst[base + 2] = s2;
        }
    };
    // Picker and export jobs already run under their own worker limit.
    let bands = if rayon::current_thread_index().is_some() {
        spektrafilm_gpu::PreviewBands::default()
    } else {
        spektrafilm_gpu::PreviewBands::for_pixels(n_pix.saturating_mul(n_wl))
    };
    let stripes = bands.stripes();
    if stripes > 1 && n_pix >= 64 * stripes {
        // 1,024 pixels per worker keeps a bounded cancellation interval
        // without scheduling another pool join every 64 pixels.
        const STRIPE_PIXELS: usize = 1024;
        let wave_pix = STRIPE_PIXELS * stripes;
        for (wave_idx, wave_dst) in data.chunks_mut(wave_pix * channels).enumerate() {
            let wave_start = wave_idx * wave_pix;
            let blocks = (wave_dst.len() / channels).div_ceil(64);
            for _ in 0..blocks {
                if !checkpoint() {
                    return Err("Spectral preparation cancelled".into());
                }
            }
            let items: Vec<(usize, &mut [f64])> = wave_dst
                .chunks_mut(STRIPE_PIXELS * channels)
                .enumerate()
                .map(|(i, sl)| (wave_start + i * STRIPE_PIXELS, sl))
                .collect();
            bands.run_many(items, |(start, sl)| contract_chunk(start, sl));
        }
    } else {
        for (block_idx, dst) in data.chunks_mut(64 * channels).enumerate() {
            if !checkpoint() {
                return Err("Spectral preparation cancelled".into());
            }
            contract_chunk(block_idx * 64, dst);
        }
    }

    Ok(TcLut {
        size,
        channels,
        data,
    })
}

/// Compute the midgray normalization factor for Hanatos2025.
///
/// Port of Python: `raw_midgray = einsum('k,km->m', illuminant * 0.184, sensitivity)`
/// then normalize by `raw_midgray[1]` (green channel).
pub fn compute_midgray_normalization(sensitivity: &[[f64; 3]], illuminant: &[f32]) -> f64 {
    let n_wl = sensitivity.len().min(illuminant.len());
    let mut raw_midgray = [0.0f64; 3];
    for wl in 0..n_wl {
        for c in 0..3 {
            raw_midgray[c] += illuminant[wl] as f64 * 0.184 * sensitivity[wl][c];
        }
    }
    if raw_midgray[1] > 1e-10 {
        1.0 / raw_midgray[1]
    } else {
        1.0
    }
}

/// Public re-export: pairwise sum for f64 spectra/wavelength reductions.
/// See `pairwise_sum_f64` doc below.
pub fn pairwise_sum_f64_pub(xs: &[f64]) -> f64 {
    pairwise_sum_f64(xs)
}

/// Pairwise (recursive-halving) f64 summation. Matches numpy's
/// `np.add.reduce` reduction pattern, which is what `np.sum` uses for
/// 1-D arrays. For 81 elements this is recursive halving; the result
/// differs from a naive left-to-right sum by 1-2 ULPs but matches numpy
/// bit-for-bit.
fn pairwise_sum_f64(xs: &[f64]) -> f64 {
    match xs.len() {
        0 => 0.0,
        1 => xs[0],
        2 => xs[0] + xs[1],
        n => {
            let mid = n / 2;
            pairwise_sum_f64(&xs[..mid]) + pairwise_sum_f64(&xs[mid..])
        }
    }
}

/// Evaluate the erf4 spectral bandpass window.
/// params: (c_uv, sigma_uv, c_ir, sigma_ir)
/// Returns [81][3] window values (same for all 3 channels in erf4 model).
fn eval_erf4_bandpass(params: &[f64]) -> Vec<[f64; 3]> {
    let sqrt2 = std::f64::consts::SQRT_2;
    let c_uv = params[0];
    let sigma_uv = params[1];
    let c_ir = params[2];
    let sigma_ir = params[3];

    let mut window = vec![[0.0f64; 3]; N_WAVELENGTHS];
    for i in 0..N_WAVELENGTHS {
        let wl = spectral::WAVELENGTH_MIN as f64 + (i as f64) * spectral::WAVELENGTH_STEP as f64;
        let edge_uv = 0.5 * (1.0 + erf((wl - c_uv) / (sigma_uv * sqrt2)));
        let edge_ir = 0.5 * (1.0 - erf((wl - c_ir) / (sigma_ir * sqrt2)));
        let w = edge_uv * edge_ir;
        window[i] = [w, w, w];
    }
    window
}

/// f64 erf via libm — matches scipy.special.erf at full f64 precision.
#[inline]
fn erf(x: f64) -> f64 {
    libm::erf(x)
}
