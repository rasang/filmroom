//! Parallel baseline JPEG. A restart interval resets every DC predictor and
//! ends on a byte boundary. Encode exactly one interval per worker, then emit
//! those entropy bytes in order under one full-height header. The serial
//! encoder with the same restart interval is a byte-for-byte test oracle.
use super::*;
use rayon::prelude::*;

const WORKERS: usize = 6;
const MAX_PADDED_PIXELS: usize = 131_072;
const MAX_BAND_BYTES: usize = 3 * 1024 * 1024;

// 4:4:4 has one MCU per 8x8 pixels. Even at the widest admitted edge, the
// height is a multiple of eight and the DRI count fits in a u16.
fn layout(width: u16) -> (u16, u16) {
    let cols = usize::from(width).div_ceil(8);
    let blocks = (MAX_PADDED_PIXELS / (cols * 64)).clamp(1, 8);
    ((blocks * 8) as u16, (cols * blocks) as u16)
}

struct Band {
    bytes: Vec<u8>,
    raw: Vec<u8>,
    scan: usize,
    clipped: u64,
}

impl Write for Band {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if buf.len() > MAX_BAND_BYTES - self.bytes.len() {
            return Err(io::Error::other("JPEG band limit"));
        }
        self.bytes.extend_from_slice(buf);
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> { Ok(()) }
}

// Only inspect headers produced by our pinned encoder. Walk segment lengths
// so marker-like bytes inside ICC data cannot be mistaken for a frame header.
fn fix_header(data: &mut [u8], height: u16, restart: u16) -> Result<usize> {
    let invalid = || err("ENCODE_FAILED", "encode");
    if !data.starts_with(&[0xff, 0xd8]) || !data.ends_with(&[0xff, 0xd9]) {
        return Err(invalid());
    }
    let (mut frame, mut dri) = (false, false);
    let mut pos = 2;
    while pos + 4 <= data.len() {
        let len = u16::from_be_bytes([data[pos + 2], data[pos + 3]]) as usize;
        let end = pos + 2 + len;
        if data[pos] != 0xff || len < 2 || end > data.len() - 2 {
            return Err(invalid());
        }
        match data[pos + 1] {
            0xc0 if len == 17 => {
                data[pos + 5..pos + 7].copy_from_slice(&height.to_be_bytes());
                frame = true;
            }
            0xdd if len == 4 => dri = data[pos + 4..end] == restart.to_be_bytes(),
            0xda if frame && dri => return Ok(end),
            0xda => return Err(invalid()),
            _ => {}
        }
        pos = end;
    }
    Err(invalid())
}

pub(super) fn try_encode(
    input: &File, out: &mut File, p: &ExportParams, cancel: &AtomicBool,
    icc: &[u8], progress: EncodeProgress<'_>,
) -> Option<Result<u64>> {
    if !(512..=16_384).contains(&p.width) || p.height < 256 ||
        u64::from(p.width) * u64::from(p.height) < 1_048_576 {
        return None;
    }
    let count = std::thread::available_parallelism().ok()?.get().min(WORKERS);
    if count < 2 { return None; }
    let (rows, _) = layout(p.width as u16);
    let band_raw_bytes = usize::from(rows) * p.width as usize * 12;
    // Reserve before touching the destination. Up to 6 workers with 1 MiB stacks,
    // 3 MiB output bands, and optional reusable band-read buffers stay strictly <= 32 MiB.
    let use_band_raw = count * (1024 * 1024 + MAX_BAND_BYTES + band_raw_bytes) <= 32 * 1024 * 1024;
    let pool = rayon::ThreadPoolBuilder::new().num_threads(count)
        .stack_size(1024 * 1024).build().ok()?;
    let mut bands = Vec::with_capacity(count);
    for _ in 0..count {
        let mut bytes = Vec::new();
        bytes.try_reserve_exact(MAX_BAND_BYTES).ok()?;
        let mut raw = Vec::new();
        if use_band_raw {
            raw.try_reserve_exact(band_raw_bytes).ok()?;
            raw.resize(band_raw_bytes, 0);
        }
        bands.push(Band { bytes, raw, scan: 0, clipped: 0 });
    }
    let mut buffered = BufWriter::with_capacity(64 * 1024, out);
    let result = encode(&pool, &mut bands, input, &mut buffered, p, cancel, icc, progress)
        .and_then(|clipped| {
            buffered.flush().map_err(|e| io_error(e, "encode"))?;
            Ok(clipped)
        });
    Some(result)
}

#[allow(clippy::too_many_arguments)]
fn encode(
    pool: &rayon::ThreadPool, bands: &mut [Band], input: &File, out: &mut impl Write,
    p: &ExportParams, cancel: &AtomicBool, icc: &[u8], progress: EncodeProgress<'_>,
) -> Result<u64> {
    let (rows, interval) = layout(p.width as u16);
    let height = p.height as u16;
    let row_bytes = p.width as usize * 12;
    let total = usize::from(height.div_ceil(rows));
    let mut clipped = 0;
    let mut first = 0;
    while first < total {
        let n = bands.len().min(total - first);
        pool.install(|| bands[..n].par_iter_mut().enumerate().try_for_each(|(i, band)| -> Result<()> {
            if cancel.load(Ordering::Relaxed) { return Err(err("CANCELLED", "encode")); }
            let band_idx = first + i;
            let start = band_idx as u16 * rows;
            let end = height.min(start + rows);
            let band_len = usize::from(end - start) * row_bytes;
            band.bytes.clear();
            let reason = Rc::new(RefCell::new(None));
            // Only band 0 emits the header + ICC profile; later bands discard
            // everything before SOS, so skipping ICC avoids 500+ redundant copies.
            let band_icc = if band_idx == 0 { Some(icc) } else { None };
            // Pre-read the whole band in one pread syscall (16x fewer syscalls,
            // zero mmap page faults, zero TLB shootdowns, zero per-band allocs).
            let mut raw = std::mem::take(&mut band.raw);
            let band_slice = if raw.len() >= band_len {
                let offset = u64::from(start) * row_bytes as u64;
                if let Err(e) = read_at_all(input, &mut raw[..band_len], offset) {
                    band.raw = raw;
                    return Err(io_error(e, "encode"));
                }
                Some(&raw[..band_len])
            } else {
                None
            };
            let count = encode_rows_with_band(
                input, band_slice, band, p, start..end,
                interval, cancel, reason, band_icc, &|_, _, _| {},
            );
            band.raw = raw;
            band.clipped = count?;
            band.scan = fix_header(&mut band.bytes, height, interval)?;
            Ok(())
        }))?;
        for band in &bands[..n] {
            if cancel.load(Ordering::Relaxed) { return Err(err("CANCELLED", "encode")); }
            if first != 0 {
                let rst = 0xd0 + ((first - 1) % 8) as u8;
                out.write_all(&[0xff, rst]).map_err(|e| io_error(e, "encode"))?;
            }
            let begin = if first == 0 { 0 } else { band.scan };
            first += 1;
            let end = band.bytes.len() - if first == total { 0 } else { 2 };
            out.write_all(&band.bytes[begin..end]).map_err(|e| io_error(e, "encode"))?;
            clipped += band.clipped;
            progress((first as u32 * u32::from(rows)).min(p.height), p.height, false);
        }
    }
    Ok(clipped)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn restart_bands_match_serial_output_and_original_decoded_pixels() {
        let pool = rayon::ThreadPoolBuilder::new().num_threads(3).build().unwrap();
        let cancel = AtomicBool::new(false);
        let path = std::env::temp_dir().join(format!("film-jpeg-bands-{}", std::process::id()));
        let mut bands: Vec<_> = (0..3).map(|_| Band { bytes: vec![], raw: vec![], scan: 0, clipped: 0 }).collect();
        for (w, h, quality, space) in [
            (513, 579, 95, "sRGB"), // wrap RST7, partial MCU and final worker group
            (1024, 256, 85, "Display P3"),
            (4097, 69, 100, "Adobe RGB (1998)"),
            (16_384, 17, 1, "sRGB"),
        ] {
            let p = ExportParams {
                width: w, height: h, quality: Some(quality), format: "JPEG".into(),
                output_color_space: space.into(), budget: Budget::default(),
            };
            let icc = crate::output_color::OutputColorSpace::parse(space).unwrap().icc().unwrap();
            let mut seed = 7u32;
            let bytes: Vec<u8> = (0..w*h*3).flat_map(|_| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                (seed as f32 / u32::MAX as f32 * 1.3 - 0.15).to_le_bytes()
            }).collect();
            std::fs::write(&path, bytes).unwrap();
            let file = File::open(&path).unwrap();
            let serial = |restart| {
                let mut encoded = vec![];
                let n = encode_rows(&file, &mut encoded, &p, 0..h as u16, restart, &cancel,
                    Rc::new(RefCell::new(None)), &icc, &|_,_,_| {}).unwrap();
                (encoded, n)
            };
            let mut parallel = vec![];
            let rows = RefCell::new(0);
            let count = encode(&pool, &mut bands, &file, &mut parallel, &p, &cancel, &icc,
                &|y, total, finished| {
                    assert!(y > rows.replace(y) && y <= h && total == h && !finished);
                }).unwrap();
            assert_eq!(rows.into_inner(), h);
            let (reference, clipped) = serial(layout(w as u16).1);
            assert_eq!(count, clipped);
            assert!(reference == parallel, "serial DRI output differs for {w}x{h}");
            let (legacy, legacy_clipped) = serial(0);
            let decode = |b: &[u8]| image::load_from_memory_with_format(b, image::ImageFormat::Jpeg).unwrap().into_rgb8();
            assert_eq!(count, legacy_clipped);
            assert!(decode(&legacy) == decode(&parallel), "decoded pixels differ for {w}x{h}");
        }
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn all_parallel_layouts_fit_the_fixed_buffer_and_dri_limit() {
        for width in 512..=16_384 {
            let (rows, interval) = layout(width);
            assert!(rows >= 8 && rows % 8 == 0);
            assert_eq!(interval, width.div_ceil(8) * (rows / 8));
            assert!(usize::from(interval) * 64 <= MAX_PADDED_PIXELS);
        }
    }
}
