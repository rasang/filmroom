/// Explicit algorithm identity for diagnostics/checkpoints; not CPU-bit-exact.
pub const RESIDENT_APPROXIMATION_VERSION: &str = "resident-f32-psf6-cap64-fir256-grain-rms-v1-pchip-v1";

pub mod cpu_backend;
mod preview_bands;
pub use preview_bands::Bands as PreviewBands;
mod preview_io;
pub use preview_io::{CheckedPreviewFields, PreviewCameraField, PreviewInput, PreviewOutput, PreviewSource, ORIGINAL_PATCH_PIXELS};
#[cfg(feature = "resource-audit")]
pub mod resource_audit;
#[cfg(feature = "cuda-backend")]
pub mod cuda_backend;
#[cfg(feature = "wgpu-backend")]
pub mod wgpu_backend;

use spektrafilm_math::image::ImageBuf;

/// Maximum four stratified samples for a 384 x 384 negative thumbnail.
/// Caller admission still owns all sample/gather memory; device binding and
/// dispatch limits are checked independently before optional capture starts.
pub const MAX_FILM_DENSITY_SAMPLES: usize = 384 * 384 * 4;

/// A caller-owned thumbnail sample ID and coordinates local to the input tile.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct FilmDensitySample { pub index: u32, pub x: u32, pub y: u32 }

/// Optional, best-effort DIR-corrected normalized density BEFORE grain.
/// Each call clears `result`. None means unsupported, invalid, canceled, or
/// rejected by device limits. Valid captures share the required output map;
/// there is no separate callback, wait, or map-lag failure.
#[derive(Default, Debug)]
pub struct FilmDensityCapture {
    pub samples: Vec<FilmDensitySample>,
    pub result: Option<Vec<(u32, [f32; 3])>>,
}

/// Whole-frame QUICK cache candidates before density and before grain.
/// They share the final RGB map and never escape an interrupted submission.
#[derive(Default)]
pub struct QuickCapture {
    pub film_log: Vec<f32>,
    pub corrected_density: Vec<f32>,
}

impl QuickCapture {
    /// Only the 512px interactive frame can combine these taps. Larger
    /// previews keep their existing cancellation and memory boundaries.
    pub fn supports_shape(width: u32, height: u32) -> bool {
        (1..=512).contains(&width) && (1..=512).contains(&height)
    }
}

/// Additional explicit GPU buffers; caller must reserve this within its
/// existing tile budget without changing tile geometry. Does not include
/// driver allocations, pipeline objects, or CPU sample/result vectors.
pub fn film_density_capture_gpu_bytes(count: usize) -> Option<u64> {
    if count == 0 || count > MAX_FILM_DENSITY_SAMPLES { return None; }
    (count as u64).checked_mul(28)?.checked_add(16)
}

impl FilmDensityCapture {
    pub fn valid_for(&self, width: u32, height: u32) -> bool {
        film_density_capture_gpu_bytes(self.samples.len()).is_some()
            && width.checked_mul(height).and_then(|n| n.checked_mul(3)).is_some()
            && self.samples.iter().all(|s| s.x < width && s.y < height)
    }
}

/// The CPU image and its one-shot upload travel as a single owner.
/// Contents are immutable. The device may overwrite the upload only
/// after taking it out of this object.
pub struct ExportInput {
    pixels: Vec<f32>,
    // Unlike the CPU fallback, a device-only input may be consumed just
    // once. Its sample count survives that take for shape checks.
    samples: usize,
    finite: bool,
    #[cfg(all(feature="wgpu-backend", not(feature="resource-audit")))]
    ready: std::cell::Cell<Option<(wgpu::Device, wgpu::Buffer)>>,
    pub upload_ms: f64,
    /// Timings cross the prefetch worker boundary with their owning input.
    /// Mapped source access (including page faults) is part of map_fill_ms.
    pub map_acquire_ms: f64,
    pub map_fill_ms: f64,
    pub source_io_ms: f64,
    pub mapping_reused: Option<bool>,
    #[cfg(all(feature="wgpu-backend",not(feature="resource-audit")))]
    file_primary: bool,
}
impl From<Vec<f32>> for ExportInput {
    fn from(pixels: Vec<f32>) -> Self {
        let finite = finite_f32(&pixels);
        Self::seal(pixels, finite)
    }
}
impl ExportInput {
    fn seal(pixels: Vec<f32>, finite: bool) -> Self {
        Self { samples: pixels.len(), pixels, finite, upload_ms: 0.,
            map_acquire_ms: 0., map_fill_ms: 0., source_io_ms: 0., mapping_reused: None,
            #[cfg(all(feature="wgpu-backend",not(feature="resource-audit")))]
            file_primary: false,
            #[cfg(all(feature="wgpu-backend", not(feature="resource-audit")))]
            ready: std::cell::Cell::new(None) }
    }

    /// Validate each filled row while it is still hot. The callback cannot
    /// retain a mutable reference or turn a failed read into a valid upload.
    pub fn try_fill_rows<E>(mut pixels: Vec<f32>, row_len: std::num::NonZeroUsize,
        mut fill: impl FnMut(usize, &mut [f32]) -> Result<(), E>) -> Result<Self, E> {
        let mut finite = true;
        for (i, row) in pixels.chunks_mut(row_len.get()).enumerate() {
            fill(i, row)?;
            finite &= finite_f32(row);
        }
        Ok(Self::seal(pixels, finite))
    }

    /// Positional reads on the preview pool. Validate each completed row
    /// exactly once, including any reused pixels of a previous window.
    pub fn try_fill_preview_rows<E: Send>(
        mut pixels: Vec<f32>,
        row_len: std::num::NonZeroUsize,
        fill: impl Fn(usize, &mut [f32]) -> Result<(), E> + Sync,
    ) -> Result<Self, E> {
        let stride = row_len.get();
        let rows = pixels.len() / stride;
        if rows < 3 || pixels.len() % stride != 0 {
            return Self::try_fill_rows(pixels, row_len, fill);
        }
        let n = rows / 3;
        let (a, tail) = pixels.split_at_mut(n * stride);
        let (b, c) = tail.split_at_mut(n * stride);
        let mut status = [Ok(true), Ok(true), Ok(true)];
        let [i, j, k] = &mut status;
        PreviewBands::for_pixels(stride * rows / 3).run(
            [(0, a, i), (n, b, j), (2 * n, c, k)],
            |(first, chunk, slot)| {
                *slot = chunk.chunks_exact_mut(stride).enumerate().try_fold(true, |ok, (i, row)| {
                    fill(first + i, row)?;
                    Ok(ok & finite_f32(row))
                });
            },
        );
        let [a, b, c] = status;
        Ok(Self::seal(pixels, a? & b? & c?))
    }

    /// Parallel row fill + finite validation while rows stay L1-hot, using the
    /// caller's active Rayon pool (never spawning new threads).
    pub fn par_fill_rows(
        mut pixels: Vec<f32>,
        row_len: std::num::NonZeroUsize,
        fill: impl Fn(usize, &mut [f32]) + Sync,
    ) -> Self {
        use rayon::prelude::*;
        let stride = row_len.get();
        let rows = pixels.len().div_ceil(stride);
        let finite = if !cfg!(feature = "resource-audit")
            && rows >= 32
            && pixels.len() >= 256 * 1024
            && rayon::current_thread_index().is_some()
            && rayon::current_num_threads() > 1
        {
            const STRIP: usize = 32;
            pixels
                .par_chunks_mut(stride * STRIP)
                .enumerate()
                .map(|(strip_idx, strip)| {
                    let base = strip_idx * STRIP;
                    let mut ok = true;
                    for (local_i, row) in strip.chunks_mut(stride).enumerate() {
                        fill(base + local_i, row);
                        ok &= finite_f32(row);
                    }
                    ok
                })
                .reduce(|| true, |a, b| a & b)
        } else {
            let mut ok = true;
            for (i, row) in pixels.chunks_mut(stride).enumerate() {
                fill(i, row);
                ok &= finite_f32(row);
            }
            ok
        };
        Self::seal(pixels, finite)
    }

    // All observers borrow immutable pixels. Recovering a writable Vec consumes
    // the owner (including any unconsumed GPU buffer and the validation bit).
    pub fn all_finite(&self) -> bool { self.finite }
    pub fn into_pixels(self) -> Vec<f32> { self.pixels }
    pub fn capacity(&self) -> usize { self.pixels.capacity() }
    pub fn cpu_data(&self) -> Option<&[f32]> {
        (self.pixels.len() == self.samples).then_some(&self.pixels)
    }
    pub fn len(&self) -> usize { self.samples }
    pub fn is_empty(&self) -> bool { self.samples == 0 }
}

#[cfg(test)]
#[test]
fn filled_rows_check_every_tail_and_propagate_errors() {
    let stride = std::num::NonZeroUsize::new(7).unwrap();
    for i in 0..17 {
        let input = ExportInput::try_fill_rows(vec![0.; 17], stride, |row, dst| {
            if i / 7 == row { dst[i % 7] = f32::INFINITY; }
            Ok::<_, ()>(())
        }).unwrap();
        assert!(!input.all_finite());
    }
    assert!(ExportInput::try_fill_rows(vec![0.; 17], stride, |row, _| {
        if row == 1 { Err(()) } else { Ok(()) }
    }).is_err());
}

#[cfg(test)]
#[test]
fn recycled_export_input_is_revalidated() {
    let input = ExportInput::from(vec![1.; 7]);
    assert!(input.all_finite());
    let mut storage = input.into_pixels();
    storage[6] = f32::NAN;
    let input = ExportInput::from(storage);
    assert!(!input.all_finite());
    let mut storage = input.into_pixels();
    storage[6] = 0.;
    assert!(ExportInput::from(storage).all_finite());
}

impl std::ops::Deref for ExportInput {
    type Target = [f32];
    fn deref(&self) -> &Self::Target { &self.pixels }
}

/// A native float GPU result for a linear RGB spool or a bounded preview.
/// Avoid widening an entire tile to f64 and immediately rounding it back.
pub struct ExportRgb {
    pub width: u32,
    pub height: u32,
    pub data: Vec<f32>,
}

/// Aggregate failed tests without a branch per channel. The reduction is
/// vectorizable, including tails on rows whose widths aren't multiples of 4.
#[inline]
pub fn finite_f32(values: &[f32]) -> bool {
    values.iter().fold(0u32, |bad, v| bad | u32::from(!v.is_finite())) == 0
}

#[cfg(test)]
#[test]
fn finite_rgb_includes_tail() {
    for n in 1..68 {
        let mut a = vec![f32::MAX; n];
        assert!(finite_f32(&a));
        for v in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            a[n-1] = v;
            assert!(!finite_f32(&a));
        }
    }
}

/// A bounded, pointwise exposure prepass. One owner borrows the backend
/// for a single immutable camera setup. No image content survives a run.
pub trait FrontBoxPass {
    /// Validate the packed RGB input before any submission and return
    /// only complete area-reduced cells, including the clipped far edge.
    fn run(&mut self, data: &[f32], extent: [u32; 2],
        checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf>;

    /// A sealed original-image strip. Other backends can use the
    /// immutable CPU pixels without taking the optional one-shot upload.
    fn run_checked(&mut self, input: &ExportInput, extent: [u32; 2],
        checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf> {
        if !input.all_finite() { return None; }
        self.run(input.cpu_data()?, extent, checkpoint)
    }

    /// Export callers that admitted an additional mapped plane may keep
    /// the most recently completed exact strip until the next submission.
    fn supports_delayed_exact(&self) -> bool { false }

    /// None on failure. The first submission is a successful empty result.
    /// Every later call yields the preceding strip in order.
    fn queue_exact(&mut self, _data: &[f32], _input: Option<&ExportInput>, _extent: [u32; 2],
        _checkpoint: &mut dyn FnMut() -> bool) -> Option<Option<ImageBuf>> { None }

    fn finish_exact(&mut self) -> Option<ImageBuf> { None }

    /// Optional per-strip raw maximum produced alongside exact boxes on dual passes.
    fn last_strip_maximum(&self) -> Option<f32> { None }

    /// Switch a dual max+exact-boxes pass to max-only once highlights exceed threshold.
    fn set_boxes_needed(&mut self, _needed: bool) {}
}

pub type GaussianSeries<'a> = Box<dyn FnOnce(
    &[f32], &mut dyn FnMut() -> bool, &mut dyn FnMut(&[f32]),
) -> bool + 'a>;

/// Compute backend abstraction. Each method corresponds to a GPU-friendly
/// operation in the film simulation pipeline.
///
/// Default implementations fall back to CPU. GPU backends override the
/// spectral methods for massive speedups.
pub trait ComputeBackend: Send + Sync {
    fn colorspace_convert(&self, img: &ImageBuf, matrix: &[[f32; 3]; 3]) -> ImageBuf;
    fn cctf_encode_srgb(&self, img: &ImageBuf) -> ImageBuf;
    fn cctf_decode_srgb(&self, img: &ImageBuf) -> ImageBuf;
    fn gaussian_blur(&self, img: &ImageBuf, sigma: f32) -> ImageBuf;

    /// Reuse only completed scratch and the immutable input upload between
    /// serial Gaussian components. No work until the first invocation.
    fn gaussian_blur_session<'a>(&'a self, _img: &'a ImageBuf)
        -> Option<Box<dyn FnMut(f32) -> ImageBuf + 'a>> { None }

    /// Map complete Gaussian results in order. The consumer borrows one
    /// f32 plane until it returns. A cancelled run drains queued work before
    /// returning false. Empty or non-positive series use the scalar session.
    fn gaussian_blur_series<'a>(&'a self, _img: &'a ImageBuf)
        -> Option<GaussianSeries<'a>> { None }

    /// Serial components of a padded RGB tile. Each returned image contains
    /// exactly the requested [x, y, width, height] core. The support and edge
    /// rules are identical to blurring the entire input and then cropping.
    fn gaussian_blur_core_session<'a>(&'a self, _img: &'a ImageBuf, _core: [u32; 4])
        -> Option<Box<dyn FnMut(f32) -> ImageBuf + 'a>> { None }

    /// Blur `img` with each of `sigmas`, returning one image per sigma.
    /// GPU backends fuse the work into a single command buffer (one upload,
    /// one submit, one readback) — much cheaper than N independent
    /// `gaussian_blur` calls when N > 1. Default implementation calls the
    /// per-sigma kernel in a loop.
    fn gaussian_blur_multi(&self, img: &ImageBuf, sigmas: &[f32]) -> Vec<ImageBuf> {
        sigmas.iter().map(|&s| self.gaussian_blur(img, s)).collect()
    }
    fn table_lookup(&self, img: &ImageBuf, table_x: &[f32], table_y: &[[f32; 3]]) -> ImageBuf;
    fn lut3d_interp(&self, img: &ImageBuf, lut: &Lut3D) -> ImageBuf;

    /// Spectral scanning: density CMY → RGB via spectral integration.
    /// GPU backends override this with a compute shader.
    ///
    /// The `cat` and `xyz_to_rgb` matrices are kept separate so the CPU
    /// path can apply them as two sequential matmuls (matching Python's
    /// `colour.XYZ_to_RGB` step-by-step). Pre-combining loses ~1 ULP per
    /// output channel which compounds to ~5e-6 of drift in the bare
    /// chain. GPU may collapse for performance.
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
        cpu_backend::scan_spectral_cpu(
            density_cmy,
            channel_density,
            base_density,
            illuminant,
            normalization,
            cat,
            xyz_to_rgb,
        )
    }

    /// Spectral printing: film density CMY → print log-exposure via spectral integration.
    /// GPU backends override this with a compute shader.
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
        cpu_backend::print_spectral_cpu(
            density_cmy,
            channel_density,
            base_density,
            illuminant,
            sensitivity,
            normalization_factor,
            preflash,
        )
    }

    /// Hanatos2025 RGB → film raw exposure (the per-pixel bicubic LUT lookup).
    ///
    /// CPU implementation does the two-step CAT02 adaptation (RGB → native
    /// XYZ, then CAT02 adapt) per pixel for bit-exact Python parity —
    /// fusing both matrices into a single matmul gives a different ULP than
    /// applying them sequentially. GPU backends override and may collapse
    /// the two into a single matrix per the precision budget for live preview.
    fn hanatos2025_rgb_to_raw(
        &self,
        image: &ImageBuf,
        tc_lut: &spektrafilm_math::spectral::TcLut,
        color_space: &str,
        ref_illuminant: &[f32],
        cat16: bool,
    ) -> ImageBuf {
        spektrafilm_math::spectral::hanatos2025_rgb_to_raw(
            image,
            tc_lut,
            color_space,
            ref_illuminant,
            cat16,
        )
    }

    /// log_raw → density_cmy via per-channel curve interpolation.
    ///
    /// Called twice per render (filming.develop + printing.develop). GPU
    /// backends override with `density_curve_interp.wgsl`; CPU falls back to
    /// the f64 reference (`interpolate_exposure_to_density_f64`).
    fn density_curve_interp(
        &self,
        log_raw: &ImageBuf,
        log_exposure: &[f64],
        density_curves: &[[f64; 3]],
        gamma_factor: f64,
    ) -> ImageBuf {
        // CPU fallback — uses the f64 reference (`fast_interp_image_f64`).
        // Scalar gamma is broadcast to all channels; we just stretch the x-axis once.
        let scaled: Vec<f64> = if (gamma_factor - 1.0).abs() < 1e-12 {
            log_exposure.to_vec()
        } else {
            log_exposure.iter().map(|&v| v / gamma_factor).collect()
        };
        spektrafilm_math::interp::fast_interp_image_f64(log_raw, &scaled, density_curves)
    }

    /// Optional fused fast-path: runs filming + printing + scanning as a single
    /// GPU-resident command buffer (one upload at start, one readback at end).
    /// Returns `None` to fall back to per-stage trait methods. CPU backend
    /// always returns `None`; wgpu implements it.
    fn try_run_film_chain(&self, _params: &FilmChainParams<'_>) -> Option<ImageBuf> {
        None
    }

    /// Start a new controlled chain before any caller checkpoint observes progress.
    fn reset_thread_resident_progress(&self) {}

    /// Cooperative resident entry. A backend may checkpoint between proven
    /// completed batches, always outside its execution mutex.
    fn try_run_film_chain_controlled(&self, params: &FilmChainParams<'_>,
        checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf> {
        if !checkpoint() { return None; }
        let result = self.try_run_film_chain(params);
        if !checkpoint() { return None; }
        result
    }

    /// Optional side-channel; default backends leave capture unavailable.
    /// Preview failure does not change the required rendering result.
    fn try_run_film_chain_capture_controlled(&self, params: &FilmChainParams<'_>,
        capture: &mut FilmDensityCapture, checkpoint: &mut dyn FnMut() -> bool) -> Option<ImageBuf> {
        capture.result = None;
        self.try_run_film_chain_controlled(params, checkpoint)
    }

    /// A single GPU chain with both exact QUICK intermediate planes.
    fn try_quick_chain(&self, _params: &FilmChainParams<'_>,
        _checkpoint: &mut dyn FnMut() -> bool) -> Option<(ImageBuf, QuickCapture)> {
        None
    }

    /// A tiled export may discard its halo once every spatial stage consuming
    /// it has finished. Return either the full image or exactly the requested
    /// [x, y, width, height] core. Density samples always use the full tile.
    fn supports_front_boxes(&self) -> bool { false }

    fn prepare_front_boxes<'a>(&'a self, _front: &FrontPass<'a>, _factor: u32)
        -> Option<Box<dyn FrontBoxPass + 'a>> { None }

    /// Reduce each 8x8 block to three nonnegative channel maxima. The
    /// client folds these over every tile before any headroom operation.
    fn prepare_front_maxima<'a>(&'a self, _front: &FrontPass<'a>)
        -> Option<Box<dyn FrontBoxPass + 'a>> { None }

    /// Return the nonnegative maximum across all channels as one RGB pixel.
    /// The client still folds every submitted strip into a global maximum.
    fn prepare_front_maximum<'a>(&'a self, _front: &FrontPass<'a>)
        -> Option<Box<dyn FrontBoxPass + 'a>> { None }

    /// Original previews only. Fold complete large cells on mapped Front output,
    /// in the same row-major f64 order as the untiled downsample accumulator.
    fn prepare_front_exact_boxes<'a>(&'a self, _front: &FrontPass<'a>, _factor: u32)
        -> Option<Box<dyn FrontBoxPass + 'a>> { None }

    /// Use the same global boost shader as export, followed by the exact
    /// row-major f64 box mean. Requires complete cells (except frame edges).
    fn prepare_front_boosted_boxes<'a>(&'a self, _front: &FrontPass<'a>, _factor: u32,
        _boost: HighlightBoostGpuParams) -> Option<Box<dyn FrontBoxPass + 'a>> { None }

    /// Combined front-maximum + unboosted exact row-major f64 box mean so
    /// highlight-gated camera prepasses can skip Pass 2 when max stays below threshold.
    fn prepare_front_max_and_exact_boxes<'a>(&'a self, _front: &FrontPass<'a>, _factor: u32)
        -> Option<Box<dyn FrontBoxPass + 'a>> { None }

    fn try_front_boxes(
        &self, _params: &FilmChainParams<'_>, _factor: u32,
        _checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<ImageBuf> { None }

    /// True only for a refined tile using an already admitted post-grain
    /// negative. Prepasses and other rendering entry points ignore this flag.
    fn replaying_preview_negative(&self) -> bool { false }

    /// Whole-photo preview only. Includes the full halo and GPU post-scan,
    /// with no export readback window, checkpoint, or upload owner.
    fn try_preview_rgb(
        &self, _params: &FilmChainParams<'_>, _checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<ExportRgb> { None }

    /// Direct readback for refined previews only. The destination remains
    /// private until the whole frame, including every halo, succeeds.
    fn try_preview_into(&self, _params: &FilmChainParams<'_>, _out: &mut PreviewOutput<'_>,
        _checkpoint: &mut dyn FnMut() -> bool) -> Option<()> { None }

    /// Original-image preview only. No negative replay, export crop, or
    /// color conversion. The caller owns the unpublished f32 destination.
    fn try_preview_spatial_into(&self, _params: &FilmChainParams<'_>, _out: &mut PreviewOutput<'_>,
        _checkpoint: &mut dyn FnMut() -> bool) -> Option<()> { None }

    /// The caller bounds the number of pending mappings independently of
    /// ordinary synchronous tile working memory. A dropped ticket drains
    /// the outstanding submission without publishing pixels.
    fn try_export_pending<'a>(
        &'a self, _params: &FilmChainParams<'_>, _core: [u32; 4], _input: &ExportInput,
        _checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<ExportSubmission<'a>> { None }

    fn try_export_pending_capture<'a>(
        &'a self, _params: &FilmChainParams<'_>, _core: [u32; 4], _input: &ExportInput,
        _capture: &FilmDensityCapture, _checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<ExportSubmission<'a>> { None }

    /// Only for FilmLog and an admitted on-device SDR finish. An
    /// implementation must return precisely the requested core or fail.
    fn try_export_rgb(
        &self, _params: &FilmChainParams<'_>, _core: [u32; 4], _input: &ExportInput,
        _capture: Option<&mut FilmDensityCapture>, _checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<ExportRgb> { None }

    fn try_run_export_tile_controlled(
        &self,
        params: &FilmChainParams<'_>,
        _core: [u32; 4],
        capture: Option<&mut FilmDensityCapture>,
        checkpoint: &mut dyn FnMut() -> bool,
    ) -> Option<ImageBuf> {
        match capture {
            Some(tap) => self.try_run_film_chain_capture_controlled(params, tap, checkpoint),
            None => self.try_run_film_chain_controlled(params, checkpoint),
        }
    }

    /// True when `try_run_film_chain` returns the same post-scan output that
    /// `Pipeline::apply_post_scan` would produce (final clamp and optional
    /// sRGB encoding). Backends default to returning linear RGB and letting
    /// the pipeline apply the final CPU pass.
    fn resident_chain_applies_post_scan(&self) -> bool {
        false
    }

    /// True for f32 GPU backends where effects may trade exactness for
    /// speed (the diffusion filter uses a downsampled sum-of-Gaussians
    /// instead of the exact FFT convolution). CPU keeps the exact path.
    fn is_gpu(&self) -> bool {
        false
    }

    fn name(&self) -> &str;
}

/// Chain input pixels: either the usual f64 working image or, on the export
/// fast path, the f32 upload data read straight from the spool. The f32 form
/// skips materializing an n*24-byte f64 copy for large exports, which roughly
/// halves the CPU-side peak of the GPU full-chain attempt.
#[derive(Clone, Copy)]
pub enum ChainImage<'a> {
    F64(&'a ImageBuf),
    /// Interleaved RGB f32, row-major, width*height*3 elements.
    F32(&'a [f32], u32, u32),
    /// A sealed preupload whose samples may reside exclusively on the GPU.
    Uploaded(&'a ExportInput, u32, u32),
    /// Validated full-frame view for the strided refined preview path only.
    Preview(PreviewInput<'a>),
}

impl<'a> ChainImage<'a> {
    pub fn width(&self) -> u32 {
        match self {
            Self::F64(i) => i.width,
            Self::F32(_, w, _) | Self::Uploaded(_, w, _) => *w,
            Self::Preview(tile) => tile.rect()[2],
        }
    }
    pub fn height(&self) -> u32 {
        match self {
            Self::F64(i) => i.height,
            Self::F32(_, _, h) | Self::Uploaded(_, _, h) => *h,
            Self::Preview(tile) => tile.rect()[3],
        }
    }
    pub fn pixel_count(&self) -> usize {
        self.width() as usize * self.height() as usize
    }
    /// f32 pixels ready for GPU upload, when the input is already in that
    /// layout (export fast path).
    pub fn f32_data(&self) -> Option<&'a [f32]> {
        match self {
            Self::F32(d, _, _) => Some(d),
            Self::Uploaded(input, _, _) => input.cpu_data(),
            _ => None,
        }
    }
    pub fn is_f32(&self) -> bool {
        matches!(self, Self::F32(..) | Self::Uploaded(..))
    }
    /// The f64 working image, when the input is in that form.
    pub fn f64_image(&self) -> Option<&'a ImageBuf> {
        match self {
            Self::F64(i) => Some(i),
            _ => None,
        }
    }
}

/// Fixed donor-density noise field for omitted film. The donor is used only
/// to synthesize a grain residual, never as the image's sensitometry or colour.
#[derive(Clone, Copy, Debug)]
pub struct NeutralGrainReference {
    pub density: [f32; 3],
    pub baseline: [f32; 3],
    pub amount: f32,
}
impl NeutralGrainReference {
    pub fn valid(&self) -> bool {
        self.density.iter().all(|v| v.is_finite() && *v >= 0.)
            && self.baseline.iter().all(|v| v.is_finite())
            && self.amount.is_finite() && self.amount > 0. && self.amount <= 2.
    }
    /// Additional GPU storage while the grain stage is live. Admission must
    /// include this 12 B/pixel original-log-RGB copy in addition to grain scratch.
    pub fn workspace_bytes(width: u32, height: u32) -> Option<u64> {
        u64::from(width).checked_mul(u64::from(height))?.checked_mul(12)
    }
}

/// Explicit digital transport when film or paper is omitted. Not a stock profile.
#[derive(Clone, Copy, Debug)]
pub struct NeutralMediaGpuParams {
    pub grain_reference: Option<NeutralGrainReference>,
    pub film_omitted: bool,
    pub paper_omitted: bool,
    /// False for positive-film direct scanning, which keeps spectral scanning.
    pub negative_readout: bool,
    pub paper_gain: [f64; 3],
    pub paper_gray_log: f64,
    pub paper_log_min: f64,
    pub paper_log_max: f64,
    pub negative_min: [f64; 3],
    pub negative_range: [f64; 3],
    pub negative_gamma: [f64; 3],
}
impl NeutralMediaGpuParams {
    pub fn valid(&self) -> bool {
        let gpu_finite=|v:f64|v.is_finite() && (v as f32).is_finite();
        if !self.film_omitted && !self.paper_omitted {return false;}
        if self.grain_reference.is_some_and(|g| !self.film_omitted || !g.valid()) { return false; }
        if self.negative_readout && (self.film_omitted || !self.paper_omitted) {return false;}
        if self.film_omitted && !self.paper_omitted &&
            (!gpu_finite(self.paper_gray_log) || !gpu_finite(self.paper_log_min) || !gpu_finite(self.paper_log_max) || (self.paper_log_min as f32) >= (self.paper_log_max as f32) || self.paper_gain.iter().any(|v|!gpu_finite(*v)||*v<0.)) {return false;}
        if self.negative_readout && (self.negative_min.iter().any(|v|!gpu_finite(*v)) ||
            self.negative_range.iter().chain(self.negative_gamma.iter()).any(|v|!gpu_finite(*v)||(*v as f32)<=0.)) {return false;}
        true
    }
}

/// Common optical-density domain shared by CPU and GPU interpolation.
#[derive(Clone, Copy, Debug)]
pub struct SpectralGrid {
    pub size: u32,
    pub low: [f32; 3],
    pub high: [f32; 3],
}

/// A mapping borrowed from one backend and completed on the submitting
/// thread, keeping its device health and scratch accounting intact.
#[must_use]
pub struct ExportSubmission<'a> {
    resolve: Option<Box<dyn FnOnce(bool, Option<&mut FilmDensityCapture>) -> Option<ExportRgb> + 'a>>,
}
impl ExportSubmission<'_> {
    pub fn finish(mut self) -> Option<ExportRgb> {
        self.resolve.take()?(true, None)
    }
    pub fn finish_capture(mut self, capture: &mut FilmDensityCapture) -> Option<ExportRgb> {
        capture.result = None;
        self.resolve.take()?(true, Some(capture))
    }
}
impl Drop for ExportSubmission<'_> {
    fn drop(&mut self) {
        if let Some(cancel) = self.resolve.take() {
            // A second panic during unwinding would abort the process.
            // SubmittedWork still retires the device on uncertain completion.
            if std::thread::panicking() {
                let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| cancel(false, None)));
            } else {
                let _ = cancel(false, None);
            }
        }
    }
}

/// Recipe-owned calibration vectors shared by all tiles. A live PreparedGpuTables
/// holds another strong reference, so editing an Arc with make_mut detaches it.
#[derive(Default, Clone)]
pub struct PreparedGpuProfile {
    pub film_log_exp: Vec<f64>,
    pub film_curves_norm: Vec<[f64; 3]>,
    pub film_channel_density: Vec<[f64; 3]>,
    pub film_base_density: Vec<f64>,
    pub print_illuminant: Vec<f64>,
    pub print_sens: Vec<[f64; 3]>,
    pub print_log_exp: Vec<f64>,
    pub print_curves: Vec<[f64; 3]>,
    pub print_channel_density: Vec<[f64; 3]>,
    pub print_base_density: Vec<f64>,
    pub viewing_illu: Vec<f64>,
    pub scan_film: bool,
    pub dir_curves: Option<std::sync::Arc<[[f64; 3]]>>,
    pub grain: Option<GrainSublayersGpu>,
}

/// Immutable profile inputs. A cache can only use this generation for data
/// borrowed from these exact private copies. Unrelated caller-owned arrays
/// (even at an allocator-reused address) always take the byte-checked path.
#[derive(Default)]
pub struct PreparedGpuTables {
    tc: Option<spektrafilm_math::spectral::TcLut>,
    cmax: Option<Vec<f64>>,
    #[cfg(feature = "wgpu-backend")]
    profile: Option<std::sync::Arc<PreparedGpuProfile>>,
    #[cfg(feature = "wgpu-backend")]
    converted: wgpu_backend::ConvertedProfile,
    #[cfg(all(feature="wgpu-backend", not(feature="resource-audit")))]
    generation: std::sync::Arc<()>,
}
impl PreparedGpuTables {
    pub fn new(tc: Option<&spektrafilm_math::spectral::TcLut>, cmax: Option<&[f64]>) -> Self {
        Self { tc: tc.cloned(), cmax: cmax.map(<[f64]>::to_vec), ..Self::default() }
    }

    pub fn for_profile(
        tc: Option<&spektrafilm_math::spectral::TcLut>,
        cmax: Option<&[f64]>,
        profile: std::sync::Arc<PreparedGpuProfile>,
    ) -> Self {
        #[cfg(not(feature = "wgpu-backend"))]
        let _ = profile;
        Self {
            #[cfg(feature = "wgpu-backend")]
            profile: Some(profile),
            ..Self::new(tc, cmax)
        }
    }

    pub fn tc_lut(&self) -> Option<&spektrafilm_math::spectral::TcLut> { self.tc.as_ref() }
    pub fn cmax(&self) -> Option<&[f64]> { self.cmax.as_deref() }
}

/// All inputs to the GPU-resident film chain. Bundled into a struct so the
/// trait method stays object-safe and adding more optional stages (halation,
/// DIR couplers, …) doesn't churn every callsite.
#[derive(Clone)]
pub struct FilmChainParams<'a> {
    pub prepared_tables: Option<&'a PreparedGpuTables>,
    pub print_grid: Option<SpectralGrid>,
    pub scan_grid: Option<SpectralGrid>,
    pub neutral_media: Option<NeutralMediaGpuParams>,
    pub start_at: ChainStart,
    /// Large export and bounded preview tiles: fence spatial batches, preserving GPU intermediates.
    pub stage_batched: bool,
    /// Global top-left of the input when wide optical blurs use a coarser grid.
    pub multiscale_origin: Option<[u32; 2]>,
    pub image: ChainImage<'a>,
    /// RGB → film-raw front pass (the configured upsampler).
    pub front: FrontPass<'a>,
    pub film_log_exposure: &'a [f64],
    pub film_density_curves_normalized: &'a [[f64; 3]],
    pub film_gamma: f64,
    pub film_channel_density: &'a [[f64; 3]],
    pub film_base_density: &'a [f64],
    pub print_illuminant: &'a [f64],
    pub print_sensitivity: &'a [[f64; 3]],
    pub print_normalization_factor: f64,
    pub print_log_exposure: &'a [f64],
    pub print_density_curves: &'a [[f64; 3]],
    pub print_gamma: f64,
    pub print_channel_density: &'a [[f64; 3]],
    pub print_base_density: &'a [f64],
    /// Constant enlarger preflash raw 3-vector, added to the print exposure
    /// before the inner log10 (Python `_compute_raw_preflash`). `[0; 3]` off.
    pub preflash: [f64; 3],
    pub viewing_illuminant: &'a [f64],
    pub scan_normalization: f64,
    pub scan_xyz_to_rgb: &'a [[f64; 3]; 3],
    /// B&W/slide scanner luminance remap `(m, q)` applied per-pixel on the
    /// scan XYZ (`clip(m·Y+q, 0, 1)/(Y+1e-10)`). `None` is identity. The
    /// filming/printing exposure halves of the correction are folded by the
    /// caller into `rgb_to_adapted_xyz` / `print_normalization_factor`.
    pub bw_xyz_remap: Option<(f64, f64)>,
    /// Scan the developed film directly instead of printing onto paper.
    /// When true the print_spectral + print density-curve passes are
    /// skipped and scan_spectral runs on the film density buffer using the
    /// film's `film_channel_density` / `film_base_density` (the caller sets
    /// `viewing_illuminant` / `scan_normalization` / `scan_xyz_to_rgb` from
    /// the film's viewing illuminant). Mirrors the CPU `scan_film` path.
    pub scan_film: bool,
    /// Optional halation pass — when `Some`, inserted on the raw film
    /// exposure buffer between hanatos2025 and log10.
    pub halation: Option<HalationGpuParams>,
    /// Optional DIR (development inhibitor release) couplers pass — when
    /// `Some`, inserted on the film density buffer between filming and
    /// printing. Re-interpolates density curves using `density_curves_0`.
    pub dir_couplers: Option<DirCouplersGpuParams<'a>>,
    /// Optional grain pass — Poisson-binomial particle model on the film
    /// density buffer, after DIR couplers and before print spectral.
    /// Uses normal-approximation sampling on the GPU (matches what the
    /// CPU path does for typical λ > 30 / variance > 9 regimes).
    pub grain: Option<GrainGpuParams>,
    /// Optional viewing glare pass — applied after scan spectral on the
    /// final RGB buffer. Lognormal-distributed per-pixel surface noise +
    /// blur + per-channel illuminant offset.
    pub glare: Option<GlareGpuParams>,
    /// Optional output gamut compression pass — applied after glare on
    /// the final RGB buffer, before unsharp (matching the CPU scanning
    /// order). When set, scan_spectral skips its [0,1] clamp so the
    /// compressor sees the out-of-gamut values it needs.
    pub gamut: Option<GamutGpuParams<'a>>,
    /// Optional unsharp mask pass — applied after glare (last step
    /// before readback). Blur σ in pixels + amount scalar; both come
    /// from `scanner.unsharp_mask`.
    pub unsharp: Option<UnsharpGpuParams>,
    /// Optional camera lens Gaussian blur on the raw film exposure buffer,
    /// after camera diffusion and before halation.
    pub camera_lens_blur_px: Option<f32>,
    /// Optional scanner lens Gaussian blur on the final RGB buffer, after
    /// glare/gamut compression and before unsharp.
    pub scanner_lens_blur_px: Option<f32>,
    /// Optional highlight reconstruction on the raw film exposure buffer,
    /// immediately after the front pass and before optical scatter.
    pub highlight_boost: Option<HighlightBoostGpuParams>,
    /// Optional camera lens diffusion filter — applied on the raw film
    /// exposure buffer right after hanatos2025, before halation (matching
    /// the CPU filming order). A downsampled sum-of-Gaussians; see
    /// `DiffusionGpuPlan`. Used by the whole-frame resident chain; the
    /// banded chain sets `diffusion_scattered` instead.
    pub diffusion: Option<DiffusionGpuPlan>,
    /// Optional enlarger diffusion filter. Applied in the print stage on
    /// linear print raw between print_spectral and print density curves.
    /// Used by the whole-frame resident chain; the banded chain sets
    /// `enlarger_scattered` instead.
    pub enlarger_diffusion: Option<DiffusionGpuPlan>,
    /// Banded-chain camera diffusion: precomputed whole-frame scattered
    /// field, mixed in at the same point as `diffusion`. Mutually exclusive
    /// with `diffusion` (the scattered form takes precedence when both are
    /// set, and the full plan is ignored).
    pub diffusion_scattered: Option<DiffusionScatteredGpu<'a>>,
    /// Banded-chain enlarger diffusion: precomputed whole-frame scattered
    /// field, mixed in at the same point as `enlarger_diffusion`.
    pub enlarger_scattered: Option<DiffusionScatteredGpu<'a>>,
    /// Where the chain stops. Everything except `Full` exists for the banded
    /// diffusion pre-pass; the normal render paths always pass `Full`.
    pub stop_after: ChainStop,
    /// The print_exposure × B&W printing correction scalar. Used by CUDA
    /// when `enlarger_diffusion` is active so it can preserve the CPU
    /// print-stage ordering around preflash.
    pub print_exposure_scale: f64,
    /// Whether the final output should be sRGB-encoded after clamping. Mirrors
    /// `RuntimeParams::io.output_cctf_encoding`.
    pub output_cctf_encoding: bool,
    /// Export-only: skip the GPU gamut-compression pass AND the final
    /// clamp+sRGB encode, returning unclamped linear RGB so the caller can run
    /// the exact f64 CPU gamut compressor + post-scan. The scan-spectral pass
    /// still skips its [0,1] clamp so out-of-gamut values survive to the CPU.
    /// Preview paths leave this `false` (gamut runs on the GPU in f32).
    pub defer_gamut_to_cpu: bool,
}

/// RGB → film-raw front pass of the GPU-resident chain. Both variants are
/// homogeneous in the input RGB, so the caller folds the exposure scale
/// (auto-exposure × EV compensation × B&W filming correction) into the
/// matrix — no separate scale pass.
#[derive(Clone)]
pub enum FrontPass<'a> {
    /// Hanatos2025 spectral upsampling: per-pixel chromaticity LUT lookup.
    Hanatos2025 {
        tc_lut: &'a spektrafilm_math::spectral::TcLut,
        /// Combined input-RGB → CAT-adapted-XYZ matrix (row-major).
        rgb_to_adapted_xyz: [[f64; 3]; 3],
    },
    /// Mallett2019 reflectance-basis upsampling: one rgb → raw 3×3 matmul
    /// (`core · M_cs`, see `spektrafilm-core/src/mallett.rs`).
    Mallett2019 { matrix: [[f64; 3]; 3] },
}

/// Pre-computed plan for the GPU-resident diffusion filter. The per-channel
/// PSF is decomposed into Gaussian components (6 per PSF sub-component) and
/// the whole scattered field is computed on an image downsampled by `d` so
/// the blur σ stay small. `sigmas`/`coeffs` are parallel: component `i`
/// blurs the downsampled image at `sigmas[i]` (working-resolution px) and
/// adds `coeffs[i]` (per-channel) into the accumulator.
#[derive(Debug, Clone)]
pub struct DiffusionGpuPlan {
    pub d: u32,
    pub small_w: u32,
    pub small_h: u32,
    pub p_s: f32,
    pub sigmas: Vec<f32>,
    pub coeffs: Vec<[f32; 3]>,
}

/// Input color domain of the resident chain.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChainStart { Rgb, FilmLog, CorrectedDensity, PostHalationRaw }

/// Where the resident film chain should stop, and what it returns. The
/// default is [`ChainStop::Full`]; the other variants exist for the banded
/// diffusion pre-pass, which taps the chain state at a diffusion filter's
/// input point so the (global) scattered field can be computed once for the
/// whole frame instead of per band.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChainStop {
    /// Raw film exposure after camera optics and scatter, before physical PSF.
    ScatteredRaw,
    /// Exact f32 density after DIR, before grain.
    CorrectedDensity,
    /// Camera optics completed; returns unclamped f32 film log exposure.
    FilmLog,
    /// Run the whole chain; the readback holds the final RGB.
    Full,
    /// Stop right after the front pass + highlight boost; the readback holds
    /// the raw film exposure — the camera-diffusion input. Later stages
    /// (diffusion, lens blur, halation, …) are neither built nor encoded.
    Front,
    /// Stop after print spectral + log-to-linear; the readback holds the
    /// linear print light — the enlarger-diffusion input. Print density
    /// curves, scan spectral and everything downstream are skipped. Only
    /// meaningful when `scan_film` is false.
    PrintLinear,
}

/// Precomputed whole-frame diffusion scattered field (already downsampled +
/// blurred at 1/d resolution), consumed by the *banded* resident chain: the
/// global part of the diffusion filter is done, so each band only needs the
/// local part — bilinear-upsample its row window from the small field and
/// mix `(1-p_s)·img + p_s·scattered` at the diffusion point. Produced by
/// `Pipeline::diffusion_scattered_fields_gpu`.
#[derive(Debug, Clone, Copy)]
pub struct DiffusionScatteredGpu<'a> {
    pub band_x0: u32,
    /// [x,y,width,height] in global small-pixel coordinates.
    pub crop: [u32; 4],
    /// `small_w*small_h*3` interleaved f32, row-major — the blurred scattered
    /// field of the WHOLE frame at 1/d resolution.
    pub field: &'a [f32],
    pub small_w: u32,
    pub small_h: u32,
    /// The downsample factor the field was computed at.
    pub d: u32,
    /// Scatter mix strength.
    pub p_s: f32,
    /// Global row index of this band's row 0 (halo rows included), so the
    /// upsample window lines up with the whole-frame field.
    pub band_y0: u32,
}

impl DiffusionScatteredGpu<'_> {
    /// Exact conservative bilinear footprint in global small-pixel coordinates.
    /// Uses the same f32 arithmetic as WGSL (including large-coordinate rounding).
    pub fn required_crop(small_w: u32, small_h: u32, d: u32,
        x: u32, y: u32, width: u32, height: u32) -> Option<[u32; 4]> {
        if small_w == 0 || small_h == 0 || d == 0 || width == 0 || height == 0 { return None; }
        let end_x = x.checked_add(width - 1)?;
        let end_y = y.checked_add(height - 1)?;
        let bounds = |start: u32, end: u32, size: u32| {
            let sample = |v: u32| (((v as f32 + 0.5) * (1.0 / d as f32) - 0.5)
                .clamp(0.0, (size - 1) as f32).floor() as u32).min(size - 1);
            let lo = sample(start);
            let hi = sample(end).saturating_add(1).min(size - 1);
            (lo, hi - lo + 1)
        };
        let (cx, cw) = bounds(x, end_x, small_w);
        let (cy, ch) = bounds(y, end_y, small_h);
        Some([cx, cy, cw, ch])
    }

    pub fn valid_for(&self, width: u32, height: u32) -> bool {
        self.valid_for_input(width, height, None)
    }

    /// Geometry and mix strength belong to each tile. Only a finite-value
    /// scan of the exact same immutable preview allocation is reusable.
    pub fn valid_for_input(&self, width: u32, height: u32, input: Option<PreviewInput<'_>>) -> bool {
        let Some([x, y, w, h]) = Self::required_crop(self.small_w, self.small_h, self.d,
            self.band_x0, self.band_y0, width, height) else { return false; };
        let [cx, cy, cw, ch] = self.crop;
        let Some(ex) = cx.checked_add(cw) else { return false; };
        let Some(ey) = cy.checked_add(ch) else { return false; };
        let Some(len) = (cw as usize).checked_mul(ch as usize).and_then(|n| n.checked_mul(3)) else { return false; };
        cw > 0 && ch > 0 && ex <= self.small_w && ey <= self.small_h
            && cx <= x && cy <= y && ex >= x + w && ey >= y + h
            && self.field.len() == len && self.p_s.is_finite()
            && (input.is_some_and(|tile| tile.checked_field(self.field)) || finite_f32(self.field))
    }
}

/// One physical back-reflection blur term inside a batched preview block.
#[derive(Debug, Clone, Copy)]
pub struct PreviewPhysicalTerm {
    /// Offset in f32 elements inside the packed input slice (aligned to device storage offset alignment).
    pub in_offset_f32: u32,
    /// Input strip dimensions `[width, height]`.
    pub extent: [u32; 2],
    /// Crop rectangle `[x, y, keep_w, keep_h]` inside `extent`.
    pub crop: [u32; 4],
    /// Reduced-grid target area `[target_x, target_y, target_w, target_h]`.
    pub target: [u32; 4],
    /// Full reduced-grid dimensions `[grid_w, grid_h]`.
    pub grid: [u32; 2],
    /// Optical reduction factor (`1`, `2`, or `4`).
    pub d: u32,
    /// RGB channel index (`0`, `1`, or `2`).
    pub channel: u32,
    /// Physical halation component index (`0..4`).
    pub component: u32,
    /// Reduced-grid Gaussian sigma.
    pub sigma: f32,
    /// Signed accumulation weight for this term.
    pub weight: f32,
}

/// Parameters for fusing all physical halation terms of one preview FilmLog block on GPU.
#[derive(Debug, Clone, Copy)]
pub struct PreviewPhysicalBlock {
    /// Output FilmLog cell `[x, y, width, height]` in full-image coordinates.
    pub cell: [u32; 4],
    /// Offset in f32 elements of interleaved RGB `ScatteredRaw` for `cell` inside the packed input slice.
    /// Ignored when `raw_planes` is `Some`.
    pub raw_offset_f32: u32,
    /// Optional per-channel `[in_offset_f32, stride_w, crop_x, crop_y]` into `d == 1` planes
    /// inside `packed_inputs`, eliminating the separate interleaved `raw` copy.
    pub raw_planes: Option<[[u32; 4]; 3]>,
    /// Per-channel halation scale.
    pub scale: [f32; 3],
    /// Whether to apply `1 / (1 + scale[c])` renormalization before `log10`.
    pub normalize: bool,
    /// Return the linear blend for the export's CPU FilmLog endpoint.
    pub linear_output: bool,
}

#[derive(Debug, Clone, Copy)]
pub struct HighlightBoostGpuParams {
    /// Film-specific shared RGB headroom after the user highlight boost.
    pub headroom_ev: f32,
    pub headroom_from_ev: f32,
    pub headroom_to_ev: f32,
    /// Whole-image front-pass maximum for banded exports, never a band maximum.
    pub max_raw_override: Option<f32>,
    pub boost_ev: f32,
    pub boost_range: f32,
    pub protect_ev: f32,
}

impl HighlightBoostGpuParams {
    /// Check after narrowing to f32. Distinct profile endpoints may round to
    /// the same value, for which WGSL smoothstep has no defined result.
    pub(crate) fn valid_headroom(&self) -> bool {
        self.headroom_ev == 0.0 || (self.headroom_ev.is_finite()
            && self.headroom_from_ev.is_finite() && self.headroom_to_ev.is_finite()
            && self.headroom_to_ev > self.headroom_from_ev)
    }
}

/// DIR couplers parameters for the GPU-resident matmul + diffusion + final
/// density-curve re-interpolation pass. Mirrors the CPU
/// `apply_density_correction`.
#[derive(Debug, Clone, Copy)]
pub struct DirCouplersGpuParams<'a> {
    /// Already-scaled `couplers_matrix * amount`, row-major.
    pub couplers_matrix_scaled: [[f32; 3]; 3],
    /// Per-channel max density from the normalized curves (used only when
    /// `is_positive` is true; ignored otherwise).
    pub density_max: [f32; 3],
    pub is_positive: bool,
    pub diffusion_size_px: f32,
    pub diffusion_tail_px: f32,
    pub diffusion_tail_weight: f32,
    /// "Density curves before DIR" — re-interpolated by the final shader
    /// pass with the corrected log-exposure.
    pub density_curves_0: &'a [[f64; 3]],
    pub log_exposure: &'a [f64],
    pub gamma_factor: f64,
}

/// Exact CPU sublayer grain model data (`apply_grain_layers`). When attached
/// to [`GrainGpuParams::sublayers`], the GPU runs the per-sublayer particle
/// model (curve-interpolated sublayer densities + per-sublayer particle
/// sizes) instead of the simple per-channel model. This is what the CPU
/// export/preview uses by default (`grain.sublayers_active == true`).
///
/// f32 particle sampling is statistically modeled, not NumPy-bit-identical.
/// Dye-cloud spread is approximated by a combined post-blur and active
/// microstructure is retained as a separately blurred multiplicative field.
#[derive(Debug, Clone)]
pub struct GrainSublayersGpu {
    /// `+1.0` for negative film, `-1.0` for positive (reversal) film.
    pub sign: f32,
    /// Number of curve points (`axis.len()/4`, `layers.len()/12`).
    pub n_points: u32,
    /// Per curve point, per channel: `sign * normalized_density_curve[ch]`.
    /// Laid out as `n_points` consecutive `[f32; 4]` (xyz = channel, w = pad).
    pub axis: std::sync::Arc<[f32]>,
    /// Per curve point, per sublayer, per channel:
    /// `density_curves_layers[point][sl][ch]`. Laid out as `n_points * 3`
    /// consecutive `[f32; 4]` (`point*3 + sl`, xyz = channel, w = pad).
    pub layers: std::sync::Arc<[f32]>,
    /// Per `(channel*3 + sublayer)`: `(dmax, od_particle, particles, dmin)`.
    pub sl_params: [[f32; 4]; 9],
}

/// Grain parameters for the GPU-resident Poisson-binomial particle model.
/// Mirrors `apply_grain_to_density`: per-channel n_particles_per_pixel
/// already divided by `n_sub_layers`, density_max already includes
/// `density_min`, etc. When `sublayers` is `Some`, the exact CPU
/// `apply_grain_layers` sublayer model is used instead and the simple
/// `density_max`/`n_particles_per_pixel`/`n_sub_layers` fields are ignored.
#[derive(Debug, Clone)]
pub struct GrainGpuParams {
    pub density_min: [f32; 3],
    pub density_max: [f32; 3],
    pub n_particles_per_pixel: [f32; 3],
    pub grain_uniformity: [f32; 3],
    pub n_sub_layers: u32,
    pub base_seed: u32,
    pub grain_blur: f32,
    pub fast_sublayer_sampling: bool,
    /// Active lognormal microstructure: (standard deviation, blur spread px).
    pub microstructure: Option<[f32; 2]>,
    /// One shared noise field across all channels (B&W single emulsion)
    /// instead of independent per-channel RNG streams.
    pub monochrome: bool,
    /// Global pixel index of the first pixel of the chain input. Banded
    /// export sets this to the band's global start so the per-pixel RNG
    /// seeds match the whole-frame run; 0 for whole-frame dispatches.
    pub pixel_offset: u32,
    /// Whole-frame row stride for coordinate-stable rectangular tiles.
    pub full_width: u32,
    /// Exact CPU sublayer model data; `None` selects the simple model.
    pub sublayers: Option<GrainSublayersGpu>,
}

/// Output gamut compression parameters for the GPU-resident per-pixel pass.
/// CPU equivalent: `OutputGamutCompress::compress`. The `C_max(L, h)` table
/// is baked once on the CPU (bisection against the output cube) and uploaded
/// as a storage buffer; the shader only does the per-pixel forward/inverse
/// perceptual transform + Reinhard knee.
#[derive(Debug, Clone, Copy)]
pub struct GamutGpuParams<'a> {
    /// 0 = aces_rgc, 1 = oklch, 2 = oklrab, 3 = cam16ucs — must match the
    /// mode dispatch in `gamut_compress.wgsl`.
    pub mode: u32,
    /// Reinhard knee on normalized chroma: (threshold, limit, power).
    pub knee: [f32; 3],
    /// One-sided lightness compression (threshold, limit, power); `None` off.
    pub lightness: Option<[f32; 3]>,
    /// Perceptual lightness of the output white (1.0 OkLab, ~100 CAM16-UCS).
    pub l_white: f32,
    /// Lightness-axis bounds of the `C_max` table grid.
    pub l_min: f32,
    pub l_max: f32,
    /// `C_max(L, h)` table, row-major `[n_l][n_h]`. Empty for aces_rgc.
    pub cmax: &'a [f64],
    pub n_l: u32,
    pub n_h: u32,
}

/// Unsharp mask parameters: blur sigma in pixels and amount.
#[derive(Debug, Clone, Copy)]
pub struct UnsharpGpuParams {
    pub sigma_px: f32,
    pub amount: f32,
}

/// Viewing glare parameters for the GPU-resident lognormal + blur + apply
/// pass. CPU equivalent: `compute_random_glare_amount` followed by
/// `add_glare_with_amount`.
#[derive(Debug, Clone, Copy)]
pub struct GlareGpuParams {
    /// LogNormal μ and σ derived on the CPU from `percent` + `roughness`.
    pub mu: f32,
    pub sigma: f32,
    pub blur_px: f32,
    pub base_seed: u32,
    /// `(XYZ→RGB) * illuminant_xyz`, pre-divided by 100. The shader
    /// just multiplies the lognormal scalar by this per-channel offset.
    pub rgb_offset: [f32; 3],
    /// Global pixel index of the first pixel of the chain input. Banded
    /// export sets this to the band's global start so the per-pixel RNG
    /// seeds match the whole-frame run; 0 for whole-frame dispatches.
    pub pixel_offset: u32,
    /// Whole-frame row stride for coordinate-stable rectangular tiles.
    pub full_width: u32,
}

/// Physical PSF support. Small kernels match the CPU round-half-up FIR;
/// wide kernels retain full 3σ support without the historical radius cap.
/// Reserve signed-index headroom for shader x/y + kernel offsets.
pub fn back_reflection_fir_radius(sigma_px: f32) -> Option<u32> {
    let sigma = sigma_px as f64;
    let radius = if sigma_px < 3.0 { (3.0 * sigma + 0.5).floor() } else { (3.0 * sigma).ceil() };
    (sigma_px.is_finite() && sigma_px >= 0.0 && radius < (i32::MAX / 4) as f64)
        .then_some(radius as u32)
}

/// Wide, low-frequency components use a half or quarter size working grid.
pub fn optical_blur_factor(sigma: f32) -> u32 {
    if sigma >= 24.0 { 4 } else if sigma >= 12.0 { 2 } else { 1 }
}

/// Source support in original pixels, including box cells and bilinear taps.
pub fn optical_blur_support(radius: u32, sigma: f32) -> u32 {
    let factor = optical_blur_factor(sigma);
    if factor == 1 {
        radius
    } else {
        radius.div_ceil(factor).saturating_add(2).saturating_mul(factor)
    }
}

/// Conservative twelve-kernel storage plus construction/upload scratch.
/// Shared by whole/tiled exports and detail preflight, including disabled-GPU builds.
pub fn back_reflection_working_bytes(base_um: f64, scale: f64, amount: f64, pitch_um: f64) -> Option<u64> {
    if ![base_um,scale,amount,pitch_um].iter().all(|v|v.is_finite())
        || base_um<=0. || scale<0. || amount<0. || pitch_um<=0. { return None; }
    let mut bytes=0u64;
    for component in spektrafilm_math::halation::back_reflection_components(base_um,scale,amount,pitch_um) {
        for sigma in component.sigma_px {
            let radius=back_reflection_fir_radius(sigma as f32)?;
            let kernel=u64::from(radius).checked_mul(2)?.checked_add(1)?;
            bytes=bytes.checked_add(kernel.checked_mul(24)?.checked_add(256)?)?;
        }
    }
    Some(bytes)
}

#[derive(Debug, Clone, Copy)]
pub struct HalationComponentGpu {
    pub weight: [f32; 3],
    pub sigma_px: [f32; 3],
}

/// Halation parameters for the GPU-resident scatter + multi-bounce pass.
/// Historical stocks retain averaged pixel-space widths. Physical back-
/// reflection keeps all four fitted components and their per-channel widths.
#[derive(Debug, Clone, Copy)]
pub struct HalationGpuParams {
    /// Export and original-resolution detail, including the print diffusion prepass.
    pub export_optics: bool,
    /// Four physical PSF components, with independently calibrated RGB widths.
    pub back_reflection: Option<[HalationComponentGpu; 4]>,
    pub scatter_amount: f32,
    pub scatter_core_px: f32,
    pub scatter_tail_px: f32,
    /// Per-channel tail weight. Python applies these per channel
    /// (Portra 0.78 / 0.65 / 0.67); averaging is a noticeable
    /// chromatic drift.
    pub scatter_tail_weight: [f32; 3],
    pub halation_amount: f32,
    pub halation_strength_avg: f32,
    /// Per-channel `halation_strength[c] * halation_amount`, used by the
    /// final additive pass and optional energy renormalization.
    pub halation_a_tot: [f32; 3],
    pub halation_first_sigma_px: f32,
    pub halation_n_bounces: u32,
    pub halation_bounce_decay: f32,
    pub halation_renormalize: bool,
}

pub struct Lut3D {
    pub size: u32,
    pub data: Vec<f32>,
}

/// Select the best available backend at runtime.
///
/// Honors `SPEKTRAFILM_BACKEND=cpu|cuda|wgpu` when the requested backend is compiled in.
/// Useful for benchmarking and for f64 mode where the GPU shaders truncate to f32.
pub fn select_backend() -> Box<dyn ComputeBackend> {
    let requested = std::env::var("SPEKTRAFILM_BACKEND")
        .ok()
        .map(|v| v.to_ascii_lowercase());

    if requested.as_deref() == Some("cpu") {
        tracing::info!("using CPU backend");
        return Box::new(cpu_backend::CpuBackend);
    }

    #[cfg(feature = "cuda-backend")]
    {
        if requested.as_deref() == Some("cuda") {
            if let Some(cuda) = cuda_backend::CudaBackend::new() {
                tracing::info!("using CUDA GPU backend");
                return Box::new(cuda);
            }
            tracing::warn!("CUDA backend requested but unavailable; falling back");
        }
    }

    #[cfg(not(feature = "cuda-backend"))]
    if requested.as_deref() == Some("cuda") {
        tracing::warn!("CUDA backend requested but spektrafilm-gpu was built without cuda-backend");
    }

    #[cfg(feature = "wgpu-backend")]
    {
        if requested.as_deref().is_none() || requested.as_deref() == Some("wgpu") {
            if let Some(gpu) = wgpu_backend::WgpuBackend::new() {
                tracing::info!("using wgpu GPU backend");
                return Box::new(gpu);
            }
            if requested.as_deref() == Some("wgpu") {
                tracing::warn!("wgpu backend requested but unavailable; falling back");
            }
        }
    }
    tracing::info!("using CPU backend");
    Box::new(cpu_backend::CpuBackend)
}

#[cfg(test)]
mod rectangular_field_tests {
    use super::*;
    #[test]
    fn cropped_field_requires_both_global_bilinear_taps() {
        let crop = DiffusionScatteredGpu::required_crop(8, 9, 4, 9, 13, 7, 5).unwrap();
        assert_eq!(crop, [1, 2, 4, 3]);
        let values = vec![0.25; (crop[2] * crop[3] * 3) as usize];
        let mut view = DiffusionScatteredGpu { field: &values, small_w: 8, small_h: 9,
            d: 4, p_s: 0.5, band_x0: 9, band_y0: 13, crop };
        assert!(view.valid_for(7, 5));
        view.crop[0] += 1;
        assert!(!view.valid_for(7, 5));
        view.crop = crop;
        view.d = 0;
        assert!(!view.valid_for(7, 5));
    }
    #[test]
    fn scatter_rejects_nonfinite_values_across_rows_and_outside_the_tile() {
        // Uneven RGB rows cross vector boundaries. An early tile samples
        // only part of the global field, but validation must cover it all.
        let valid = |field: &[f32]| DiffusionScatteredGpu {
            field, small_w: 11, small_h: 5, d: 3, p_s: 0.5,
            band_x0: 3, band_y0: 3, crop: [0, 0, 11, 5],
        }.valid_for(3, 4);
        let mut values = [f32::MAX; 11 * 5 * 3];
        assert!(valid(&values));
        for i in 0..values.len() {
            for v in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
                values[i] = v;
                assert!(!valid(&values), "invalid component {i}");
            }
            values[i] = f32::MAX;
        }
        assert!(valid(&values));
    }
    #[test]
    fn edge_crop_clamps_at_global_image_not_tile_boundary() {
        assert_eq!(DiffusionScatteredGpu::required_crop(8, 9, 4, 0, 0, 1, 1), Some([0, 0, 2, 2]));
        assert_eq!(DiffusionScatteredGpu::required_crop(8, 9, 4, 31, 35, 1, 1), Some([7, 8, 1, 1]));
        assert!(DiffusionScatteredGpu::required_crop(8, 9, 0, 0, 0, 1, 1).is_none());
        assert!(DiffusionScatteredGpu::required_crop(8, 9, 4, u32::MAX, 0, 2, 1).is_none());
    }
}

#[cfg(test)]
mod density_capture_tests {
    use super::*;
    #[test] fn bounded_capture_contract() {
        assert_eq!(film_density_capture_gpu_bytes(0), None);
        assert_eq!(film_density_capture_gpu_bytes(1), Some(44));
        assert_eq!(film_density_capture_gpu_bytes(MAX_FILM_DENSITY_SAMPLES), Some(16_515_088));
        assert_eq!(film_density_capture_gpu_bytes(MAX_FILM_DENSITY_SAMPLES + 1), None);
        assert_eq!(film_density_capture_gpu_bytes(usize::MAX), None);
        let mut c = FilmDensityCapture { samples: vec![FilmDensitySample { index: 99, x: 2, y: 3 }], result: None };
        assert!(c.valid_for(3, 4));
        assert!(!c.valid_for(2, 4));
        assert!(!c.valid_for(u32::MAX, 2));
        c.samples.clear(); assert!(!c.valid_for(3, 4));
    }
}

#[cfg(test)]
mod neutral_media_contract_tests {
    use super::NeutralMediaGpuParams;
    fn neutral()->NeutralMediaGpuParams {NeutralMediaGpuParams{grain_reference:None,film_omitted:true,paper_omitted:true,negative_readout:false,paper_gain:[1.;3],paper_gray_log:0.,paper_log_min:-4.,paper_log_max:2.,negative_min:[0.;3],negative_range:[1.;3],negative_gamma:[1.;3]}}
    #[test]
    fn donor_reference_is_explicit_finite_and_budgeted() {
        let mut m=neutral();
        m.grain_reference=Some(super::NeutralGrainReference {density:[1.;3],baseline:[1.;3],amount:1.});
        assert!(m.valid());
        assert_eq!(super::NeutralGrainReference::workspace_bytes(2048,1365),Some(2048*1365*12));
        m.grain_reference.as_mut().unwrap().amount=0.;assert!(!m.valid());
        m.grain_reference.as_mut().unwrap().amount=f32::NAN;assert!(!m.valid());
        m.grain_reference.as_mut().unwrap().amount=1.;
        m.grain_reference.as_mut().unwrap().density[0]=f32::INFINITY;assert!(!m.valid());
        m.grain_reference.as_mut().unwrap().density[0]=1.;
        m.film_omitted=false;assert!(!m.valid());
    }
    #[test]
    fn digital_bridge_modes_are_explicit_and_validated() {
        let mut m=neutral();assert!(m.valid());
        m.paper_omitted=false;assert!(m.valid());
        m.negative_readout=true;assert!(!m.valid());
        m.film_omitted=false;m.paper_omitted=true;assert!(m.valid());
        m.negative_range[0]=0.;assert!(!m.valid());
        m.negative_range[0]=1.;m.negative_gamma[0]=f64::NAN;assert!(!m.valid());
        m.negative_gamma[0]=1.;m.negative_readout=false;assert!(m.valid()); // positive spectral scan
        m.paper_omitted=false;assert!(!m.valid()); // ordinary chain must use None
    }
}
