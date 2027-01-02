//! Original-size row/strip exports. JPEG must remain baseline INTERLEAVED:
//! progressive, optimized-Huffman and unusual sampling paths retain all DCT blocks.
use crate::{
    develop::Budget,
    error::{CodecError, Result, err, io_error},
};
use jpeg_encoder::{Encoder, ImageBuffer, JpegColorType, SamplingFactor, rgb_to_ycbcr};
use serde::{Deserialize, Serialize};
use std::{
    cell::RefCell,
    fs::{File, OpenOptions},
    io::{self, BufWriter, Read, Seek, SeekFrom, Write},
    os::{
        fd::AsRawFd,
        unix::fs::{FileExt, OpenOptionsExt},
    },
    path::Path,
    rc::Rc,
    sync::atomic::{AtomicBool, Ordering},
};
#[derive(Deserialize, Debug)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ExportParams {
    pub width: u32,
    pub height: u32,
    pub format: String,
    pub quality: Option<u8>,
    #[serde(default = "crate::output_color::default_output_color_space")]
    pub output_color_space: String,
    #[serde(default = "default_sync_output")]
    pub sync_output: bool,
    /// For JPEG/R only: clip scene-linear channels before SDR transfer, exactly
    /// as the old Kotlin pass did when writing the intermediate RGB file.
    #[serde(default)]
    pub sdr_ceiling: Option<f32>,
    #[serde(flatten)]
    pub budget: Budget,
}
fn default_sync_output() -> bool {
    true
}
#[derive(Serialize, Debug)]
#[serde(rename_all = "camelCase")]
pub struct ExportReport {
    pub format: &'static str,
    pub mime_type: &'static str,
    pub width: u32,
    pub height: u32,
    pub output_bytes: u64,
    pub estimated_peak_bytes: u64,
    pub required_disk_bytes: u64,
    pub color_space: &'static str,
    pub bit_depth: u8,
    pub output_orientation: u8,
    pub clipped_samples: u64,
}
type Reason = Rc<RefCell<Option<CodecError>>>;
fn check(cancel: &AtomicBool, reason: &Reason) -> io::Result<()> {
    if cancel.load(Ordering::Relaxed) {
        *reason.borrow_mut() = Some(err("CANCELLED", "encode"));
    }
    if reason.borrow().is_some() {
        Err(io::Error::other("CODEC_STOP"))
    } else {
        Ok(())
    }
}
struct CheckedWriter<'a> {
    file: &'a mut File,
    cancel: &'a AtomicBool,
    reason: Reason,
}
impl Write for CheckedWriter<'_> {
    fn write(&mut self, b: &[u8]) -> io::Result<usize> {
        check(self.cancel, &self.reason)?;
        self.file.write(b)
    }
    fn flush(&mut self) -> io::Result<()> {
        check(self.cancel, &self.reason)?;
        self.file.flush()
    }
}
impl Seek for CheckedWriter<'_> {
    fn seek(&mut self, s: SeekFrom) -> io::Result<u64> {
        check(self.cancel, &self.reason)?;
        self.file.seek(s)
    }
}
struct Guard<'a> {
    path: &'a Path,
    keep: bool,
}
impl Drop for Guard<'_> {
    fn drop(&mut self) {
        if !self.keep {
            let _ = std::fs::remove_file(self.path);
        }
    }
}
pub fn srgb(v: f32) -> f32 {
    let v = v.clamp(0., 1.);
    if v <= 0.0031308 {
        12.92 * v
    } else {
        1.055 * v.powf(1. / 2.4) - 0.055
    }
}
fn read_at_all(f: &File, mut b: &mut [u8], mut offset: u64) -> io::Result<()> {
    while !b.is_empty() {
        let n = f.read_at(b, offset)?;
        if n == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        b = &mut b[n..];
        offset += n as u64;
    }
    Ok(())
}
/// Rows consumed is work progress, not a promise that entropy coding/sync finished.
pub type EncodeProgress<'a> = &'a dyn Fn(u32, u32, bool);
#[path = "jpeg_quantizer.rs"]
mod jpeg_quantizer;
#[path = "hdr_rows.rs"]
mod hdr_rows;
#[path = "linear_spool.rs"]
mod linear_spool;
#[path = "photo_rows.rs"]
mod photo_rows;
#[path = "png_stream.rs"]
mod png_stream;
#[path = "png_rows.rs"]
pub(crate) mod png_rows;
#[path = "tiff_quantizer.rs"]
mod tiff_quantizer;

#[cfg(target_arch = "aarch64")]
#[path = "jpeg_neon.rs"]
mod jpeg_neon;

struct JpegRows<'a> {
    file: &'a File,
    first_buffered: std::cell::Cell<Option<usize>>,
    width: u16,
    height: u16,
    first_row: u16,
    ceiling: f32,
    scratch: RefCell<&'a mut [u8]>,
    cancel: &'a AtomicBool,
    reason: Reason,
    clipped: Rc<RefCell<u64>>,
    last_counted_y: RefCell<Option<u16>>,
    quantizer: jpeg_quantizer::Quantizer,
    progress: EncodeProgress<'a>,
}
impl ImageBuffer for JpegRows<'_> {
    fn get_jpeg_color_type(&self) -> JpegColorType {
        JpegColorType::Ycbcr
    }
    fn width(&self) -> u16 {
        self.width
    }
    fn height(&self) -> u16 {
        self.height
    }
    fn fill_buffers(&self, y: u16, buffers: &mut [Vec<u8>; 4]) {
        let row_bytes = usize::from(self.width) * 12;
        let mut scratch = self.scratch.borrow_mut();
        let y_index = usize::from(y);
        let rows_per_read = scratch.len() / row_bytes;
        let first = y_index / rows_per_read * rows_per_read;
        let result = check(self.cancel, &self.reason).and_then(|_| {
            if self.first_buffered.get() != Some(first) {
                let offset = (usize::from(self.first_row) + first) * row_bytes;
                let size = rows_per_read.min(usize::from(self.height) - first) * row_bytes;
                read_at_all(self.file, &mut scratch[..size], offset as u64)?;
                self.first_buffered.set(Some(first));
            }
            Ok(())
        });
        if let Err(e) = result {
            if self.reason.borrow().is_none() {
                *self.reason.borrow_mut() = Some(io_error(e, "encode"));
            }
            for b in &mut buffers[..3] {
                b.extend(std::iter::repeat_n(0, self.width as usize));
            }
            return;
        }
        let offset = (y_index - first) * row_bytes;
        let row_slice = &scratch[offset..offset + row_bytes];
        let count_clipping = self.last_counted_y.replace(Some(y)) != Some(y);
        let mut clipped = 0u64;
        // The encoder can append multiple scanlines to one MCU band. Grow
        // each plane once and only fill its new suffix, keeping prior rows.
        let [luma, blue, red, _] = buffers;
        let n = usize::from(self.width);
        // Reserve the suffix once. Only commit its length after all elements
        // have been initialized, including the tail of a partial MCU.
        luma.reserve(n);
        blue.reserve(n);
        red.reserve(n);
        let (ys, cbs, crs) = (luma.spare_capacity_mut(), blue.spare_capacity_mut(), red.spare_capacity_mut());
        assert_eq!(row_slice.len(), n * 12);
        let mut quantize = |sample: &[u8]| {
            let mut v = f32::from_le_bytes(sample.try_into().unwrap());
            // Never silently clamp NaN or infinity to the JPEG/R ceiling.
            if v.to_bits() > 1f32.to_bits() && !v.is_finite() {
                *self.reason.borrow_mut() = Some(err("INVALID_INPUT", "encode"));
            }
            if v > self.ceiling {
                v = self.ceiling;
            }
            clipped += u64::from(v < 0.0 || v > 1.0);
            self.quantizer.byte(v)
        };
        #[cfg(target_arch = "aarch64")]
        let first_scalar = {
            for (group, bytes) in row_slice.chunks_exact(16 * 12).enumerate() {
                let mut rgb = [0; 48];
                for (dst, sample) in rgb.iter_mut().zip(bytes.chunks_exact(4)) {
                    *dst = quantize(sample);
                }
                let [y, cb, cr] = jpeg_neon::ycbcr16(&rgb);
                let first = group * 16;
                for i in 0..16 {
                    ys[first + i].write(y[i]);
                    cbs[first + i].write(cb[i]);
                    crs[first + i].write(cr[i]);
                }
            }
            n & !15
        };
        #[cfg(not(target_arch = "aarch64"))]
        let first_scalar = 0;
        for (i, pix) in row_slice[first_scalar * 12..].chunks_exact(12).enumerate() {
            let (y, cb, cr) = rgb_to_ycbcr(
                quantize(&pix[..4]), quantize(&pix[4..8]), quantize(&pix[8..]),
            );
            ys[first_scalar + i].write(y);
            cbs[first_scalar + i].write(cb);
            crs[first_scalar + i].write(cr);
        }
        // SAFETY: both row sources are exactly width * 12 bytes, one new
        // initialized u8 in each reserved plane per pixel. No earlier return
        // or fallible operation between the loop and these length updates.
        unsafe {
            luma.set_len(luma.len() + n);
            blue.set_len(blue.len() + n);
            red.set_len(red.len() + n);
        }
        drop(scratch);
        if count_clipping { *self.clipped.borrow_mut() += clipped; }
        if self.reason.borrow().is_none() && count_clipping {
            (self.progress)(u32::from(y) + 1, u32::from(self.height), false);
        }
    }
}
fn jpeg(
    input: &File,
    out: &mut File,
    p: &ExportParams,
    cancel: &AtomicBool,
    reason: Reason,
    icc: &[u8],
    progress: EncodeProgress<'_>,
) -> Result<u64> {
    if let Some(result) = parallel::try_encode(input, out, p, cancel, icc, progress) {
        return result;
    }
    let writer = CheckedWriter { file: out, cancel, reason: reason.clone() };
    let mut writer = BufWriter::with_capacity(65536, writer);
    let clipped = encode_rows(input, &mut writer, p, 0..p.height as u16, 0, cancel, reason, icc, progress)?;
    writer.flush().map_err(|e| io_error(e, "encode"))?;
    Ok(clipped)
}

#[path = "parallel_jpeg.rs"]
mod parallel;

// Both serial and parallel output use these exact transfer curves, quantization,
// fixed Huffman tables and interleaved 4:4:4 scan. Offsets refer to the RGB file.
#[allow(clippy::too_many_arguments)]
fn encode_rows(
    input: &File,
    writer: &mut impl Write,
    p: &ExportParams,
    range: std::ops::Range<u16>,
    restart: u16,
    cancel: &AtomicBool,
    reason: Reason,
    icc: &[u8],
    progress: EncodeProgress<'_>,
) -> Result<u64> {
    let mut encoder = Encoder::new(writer, p.quality.unwrap_or(95));
    encoder.set_restart_interval(restart);
    encoder.set_progressive(false);
    encoder.set_optimized_huffman_tables(false);
    encoder.set_sampling_factor(SamplingFactor::F_1_1);
    encoder.add_icc_profile(icc).map_err(|_| err("ENCODE_FAILED", "encode"))?;
    let mut row = vec![0; p.width as usize * 12];
    encode_rows_with_scratch(input, &mut row, p, range, cancel, reason, progress,
        |rows| encoder.encode_image(rows))
}

#[allow(clippy::too_many_arguments)]
fn encode_rows_with_scratch(
    input: &File,
    scratch: &mut [u8],
    p: &ExportParams,
    range: std::ops::Range<u16>,
    cancel: &AtomicBool,
    reason: Reason,
    progress: EncodeProgress<'_>,
    encode: impl FnOnce(JpegRows<'_>) -> std::result::Result<(), jpeg_encoder::EncodingError>,
) -> Result<u64> {
    assert!(scratch.len() >= p.width as usize * 12);
    let clipped = Rc::new(RefCell::new(0));
    let rows = JpegRows {
        file: input,
        first_buffered: std::cell::Cell::new(None),
        width: p.width as u16,
        first_row: range.start,
        ceiling: p.sdr_ceiling.unwrap_or(f32::MAX),
        height: range.end - range.start,
        scratch: RefCell::new(scratch),
        cancel,
        reason: reason.clone(),
        clipped: clipped.clone(),
        last_counted_y: RefCell::new(None),
        progress,
        quantizer: jpeg_quantizer::Quantizer::new(
            crate::output_color::OutputColorSpace::parse(&p.output_color_space)?,
        ),
    };
    let r = encode(rows);
    if let Some(e) = reason.borrow_mut().take() {
        return Err(e);
    }
    r.map_err(|e| match e {
        jpeg_encoder::EncodingError::IoError(e) => io_error(e, "encode"),
        _ => err("ENCODE_FAILED", "encode"),
    })?;
    let count = *clipped.borrow();
    Ok(count)
}
fn tiff_error(e: ::tiff::TiffError) -> CodecError {
    match e {
        ::tiff::TiffError::IoError(e) => io_error(e, "encode"),
        _ => err("ENCODE_FAILED", "encode"),
    }
}
fn tiff16(
    input: &mut File,
    out: &mut File,
    p: &ExportParams,
    cancel: &AtomicBool,
    reason: Reason,
    icc: &[u8],
    progress: EncodeProgress<'_>,
) -> Result<u64> {
    use rayon::prelude::*;
    let writer = CheckedWriter {
        file: out,
        cancel,
        reason: reason.clone(),
    };
    let mut writer = BufWriter::with_capacity(1024 * 1024, writer);
    let color_space = crate::output_color::OutputColorSpace::parse(&p.output_color_space)?;
    let pool = parallel::shared_pool();
    // Small thumbnails do not amortize building the full 16-bit transfer.
    let quantizer = (u64::from(p.width) * u64::from(p.height) >= 1_048_576)
        .then(|| tiff_quantizer::Quantizer::get(color_space));
    let result = (|| -> Result<u64> {
        let mut encoder = ::tiff::encoder::TiffEncoder::new(&mut writer).map_err(tiff_error)?;
        let mut image = encoder
            .new_image::<::tiff::encoder::colortype::RGB16>(p.width, p.height)
            .map_err(tiff_error)?;
        image.rows_per_strip(32).map_err(tiff_error)?;
        image
            .encoder()
            .write_tag(::tiff::tags::Tag::IccProfile, icc)
            .map_err(tiff_error)?;
        image
            .encoder()
            .write_tag(::tiff::tags::Tag::Orientation, 1u16)
            .map_err(tiff_error)?;
        let mut clipped = 0u64;
        let mut written_samples = 0u64;
        let mut bytes: Vec<u8> = Vec::new();
        let mut samples: Vec<u16> = Vec::new();
        let convert_chunk = |raw: &[u8], dst: &mut [u16]| -> Result<u64> {
            let mut local_clipped = 0u64;
            for (b, slot) in raw.chunks_exact(4).zip(dst.iter_mut()) {
                let v = f32::from_le_bytes(b.try_into().unwrap());
                if !v.is_finite() {
                    return Err(err("INVALID_INPUT", "encode"));
                }
                if v <= 0.0 {
                    if v < 0.0 {
                        local_clipped += 1;
                    }
                    *slot = 0;
                } else if v >= 1.0 {
                    if v > 1.0 {
                        local_clipped += 1;
                    }
                    *slot = 65535;
                } else {
                    *slot = match quantizer {
                        Some(q) => q.word(v),
                        None => (color_space.encode(v) * 65535.0).round() as u16,
                    };
                }
            }
            Ok(local_clipped)
        };
        while image.next_strip_sample_count() > 0 {
            if cancel.load(Ordering::Relaxed) {
                return Err(err("CANCELLED", "encode"));
            }
            let n = image.next_strip_sample_count() as usize;
            bytes.resize(n * 4, 0);
            input
                .read_exact(&mut bytes)
                .map_err(|e| io_error(e, "encode"))?;
            samples.resize(n, 0);
            let strip_clipped = if let Some((pool, workers)) = pool.filter(|_| n >= 65_536) {
                let chunk_samples = n.div_ceil(workers).max(4096);
                pool.install(|| {
                    bytes
                        .par_chunks(chunk_samples * 4)
                        .zip(samples.par_chunks_mut(chunk_samples))
                        .try_fold(|| 0u64, |acc, (raw, dst)| Ok(acc + convert_chunk(raw, dst)?))
                        .try_reduce(|| 0u64, |a, b| Ok(a + b))
                })?
            } else {
                convert_chunk(&bytes, &mut samples)?
            };
            clipped += strip_clipped;
            image.write_strip(&samples).map_err(tiff_error)?;
            written_samples += n as u64;
            progress(
                (written_samples / (u64::from(p.width) * 3)) as u32,
                p.height,
                false,
            );
        }
        image.finish().map_err(tiff_error)?;
        Ok(clipped)
    })();
    if let Some(e) = reason.borrow_mut().take() {
        return Err(e);
    }
    let n = result?;
    writer.flush().map_err(|e| io_error(e, "encode"))?;
    Ok(n)
}
pub fn encode(
    input: &Path,
    output: &Path,
    p: &ExportParams,
    cancel: &AtomicBool,
) -> Result<ExportReport> {
    encode_with_progress(input, output, p, cancel, &|_, _, _| {})
}
/// `finished` is only emitted after the encoder and output sync succeed.
pub fn encode_with_progress(
    input: &Path,
    output: &Path,
    p: &ExportParams,
    cancel: &AtomicBool,
    progress: EncodeProgress<'_>,
) -> Result<ExportReport> {
    if cancel.load(Ordering::Relaxed) {
        return Err(err("CANCELLED", "encode"));
    }
    let color_space = crate::output_color::OutputColorSpace::parse(&p.output_color_space)?;
    let (format, mime, bits) = match p.format.as_str() {
        "JPEG" => ("JPEG", "image/jpeg", 8),
        "TIFF16" => ("TIFF16", "image/tiff", 16),
        _ => return Err(err("UNSUPPORTED_FORMAT", "admission")),
    };
    if p.sdr_ceiling.is_some_and(|v| format != "JPEG" || !(v > 0.0 && v <= 1.0)) {
        return Err(err("INVALID_INPUT", "admission"));
    }
    if p.quality.is_some_and(|q| q == 0 || q > 100) {
        return Err(err("INVALID_INPUT", "admission"));
    }
    if p.width == 0 || p.height == 0 {
        return Err(err("INVALID_INPUT", "admission"));
    }
    if p.width > crate::export_limits::MAX_EXPORT_EDGE
        || p.height > crate::export_limits::MAX_EXPORT_EDGE
    {
        return Err(err("EDGE_LIMIT", "admission"));
    }
    let admission = crate::export_limits::plan(p.width, p.height, format == "JPEG")
        .ok_or_else(|| err("PIXEL_LIMIT", "admission"))?;
    let peak = admission.estimated_peak_bytes;
    if p.budget
        .memory_budget_mi_b
        .checked_mul(1024 * 1024)
        .is_none_or(|b| b < peak)
    {
        return Err(err("MEMORY_BUDGET", "admission"));
    }
    let disk = admission.required_disk_bytes;
    if p.budget.disk_budget_bytes < disk {
        return Err(err("DISK_BUDGET", "admission"));
    }
    let mut input = File::open(input).map_err(|e| io_error(e, "encode"))?;
    if input.metadata().map_err(|e| io_error(e, "encode"))?.len() != admission.input_bytes {
        return Err(err("INVALID_INPUT", "encode"));
    }
    let mut out = OpenOptions::new()
        .write(true)
        .create_new(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(output)
        .map_err(|e| io_error(e, "encode"))?;
    let mut guard = Guard {
        path: output,
        keep: false,
    };
    let mut stat = std::mem::MaybeUninit::<libc::statvfs>::uninit();
    if unsafe { libc::fstatvfs(out.as_raw_fd(), stat.as_mut_ptr()) } != 0 {
        return Err(err("IO_ERROR", "admission"));
    }
    let stat = unsafe { stat.assume_init() };
    if (stat.f_bavail as u64).saturating_mul(stat.f_frsize as u64) < disk {
        return Err(err("DISK_BUDGET", "admission"));
    }
    let icc = color_space.icc()?;
    let reason = Rc::new(RefCell::new(None));
    progress(0, p.height, false);
    let clipped = if format == "JPEG" {
        jpeg(&input, &mut out, p, cancel, reason, &icc, progress)?
    } else {
        tiff16(&mut input, &mut out, p, cancel, reason, &icc, progress)?
    };
    if cancel.load(Ordering::Relaxed) {
        return Err(err("CANCELLED", "encode"));
    }
    if p.sync_output {
        out.sync_all().map_err(|e| io_error(e, "encode"))?;
    }
    let output_bytes = out.metadata().map_err(|e| io_error(e, "encode"))?.len();
    guard.keep = true;
    progress(p.height, p.height, true);
    Ok(ExportReport {
        format,
        mime_type: mime,
        width: p.width,
        height: p.height,
        output_bytes,
        estimated_peak_bytes: peak,
        required_disk_bytes: disk,
        color_space: color_space.name(),
        bit_depth: bits,
        output_orientation: 1,
        clipped_samples: clipped,
    })
}
