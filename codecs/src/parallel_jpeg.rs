//! Parallel baseline JPEG. A restart interval resets every DC predictor and
//! ends on a byte boundary. Encode exactly one interval per worker, then emit
//! those entropy bytes in order under one full-height header. The serial
//! encoder with the same restart interval is a byte-for-byte test oracle.
use super::*;
use std::collections::BTreeMap;
use std::sync::{Condvar, Mutex, OnceLock};

const WORKERS: usize = 8;
const MIB: usize = 1024 * 1024;
const MAX_PADDED_PIXELS: usize = 131_072;
const MAX_BAND_BYTES: usize = 2 * MIB;

// The first dimension of admission (width * 1024) covers MCU planes. In
// addition, reserve all worker stacks, 1 MiB for the output writer and 1 MiB
// for tables, metadata and bookkeeping. Limit both the workers AND the number
// of encoded bands in flight, instead of doubling the latter unconditionally.
fn limits(threads: usize, raw_bytes: usize) -> (usize, usize) {
    let available = (32 - threads - 2) * MIB;
    let workers = threads.min(available / (MAX_BAND_BYTES + raw_bytes));
    let window = (available - workers * raw_bytes) / MAX_BAND_BYTES;
    (workers, window.min(2 * workers))
}
const INITIAL_BAND_CAPACITY: usize = 256 * 1024;

pub(super) fn shared_pool() -> Option<(&'static rayon::ThreadPool, usize)> {
    static POOL: OnceLock<Option<(rayon::ThreadPool, usize)>> = OnceLock::new();
    POOL.get_or_init(|| {
        let count = std::thread::available_parallelism().ok()?.get().min(WORKERS);
        if count < 2 {
            return None;
        }
        let pool = rayon::ThreadPoolBuilder::new()
            .num_threads(count)
            .stack_size(1024 * 1024)
            .build()
            .ok()?;
        Some((pool, count))
    })
    .as_ref()
    .map(|(pool, count)| (pool, *count))
}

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
}

struct BandWriter<'a>(&'a mut Vec<u8>);

impl Write for BandWriter<'_> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if buf.len() > MAX_BAND_BYTES - self.0.len() {
            return Err(io::Error::other("JPEG band limit"));
        }
        self.0.extend_from_slice(buf);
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
    let (pool, count) = shared_pool()?;
    let (rows, _) = layout(p.width as u16);
    let band_raw_bytes = usize::from(rows) * p.width as usize * 12;
    // Read full restart intervals in one pread each. Unlike mapping the
    // whole file this keeps resident pages bounded and turns truncated input
    // into an ordinary recoverable read error instead of SIGBUS.
    let (count, _) = limits(count, band_raw_bytes);
    if count < 2 { return None; }
    let mut bands = Vec::with_capacity(count);
    for _ in 0..count {
        let mut bytes = Vec::new();
        bytes.try_reserve_exact(INITIAL_BAND_CAPACITY).ok()?;
        let mut raw = Vec::new();
        raw.try_reserve_exact(band_raw_bytes).ok()?;
        raw.resize(band_raw_bytes, 0);
        bands.push(Band { bytes, raw });
    }
    let mut buffered = BufWriter::with_capacity(1024 * 1024, out);
    let result = encode(pool, &mut bands, input, &mut buffered, p, cancel, icc, progress)
        .and_then(|clipped| {
            buffered.flush().map_err(|e| io_error(e, "encode"))?;
            Ok(clipped)
        });
    Some(result)
}

struct FinishedBand {
    bytes: Vec<u8>,
    scan: usize,
    clipped: u64,
}

struct SharedState {
    next_idx: usize,
    written_idx: usize,
    free_bufs: Vec<Vec<u8>>,
    done: BTreeMap<usize, FinishedBand>,
    err: Option<CodecError>,
    stop: bool,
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
    let workers = bands.len().min(total).max(1);
    let window = limits(pool.current_num_threads().min(WORKERS), usize::from(rows) * row_bytes).1.min(total).max(workers);

    // Pre-populate recycled band output buffers (up to 2x workers in flight).
    let mut free_bufs = Vec::with_capacity(window);
    for b in bands.iter_mut().take(workers) {
        free_bufs.push(std::mem::take(&mut b.bytes));
    }
    while free_bufs.len() < window {
        let mut v = Vec::new();
        if v.try_reserve_exact(INITIAL_BAND_CAPACITY).is_err() {
            break;
        }
        free_bufs.push(v);
    }
    let effective_window = free_bufs.len().max(1);
    let state = Mutex::new(SharedState {
        next_idx: 0,
        written_idx: 0,
        free_bufs,
        done: BTreeMap::new(),
        err: None,
        stop: false,
    });
    let work_cv = Condvar::new();
    let done_cv = Condvar::new();

    let mut clipped = 0u64;
    let write_res: Result<()> = pool.in_place_scope(|s| {
        for band in bands.iter_mut().take(workers) {
            let raw_buf = &mut band.raw;
            let state_ref = &state;
            let work_cv_ref = &work_cv;
            let done_cv_ref = &done_cv;
            s.spawn(move |_| {
                loop {
                    let (band_idx, mut buf) = {
                        let mut guard = state_ref.lock().unwrap();
                        loop {
                            if guard.stop || guard.next_idx >= total {
                                return;
                            }
                            if cancel.load(Ordering::Relaxed) {
                                guard.err.get_or_insert_with(|| err("CANCELLED", "encode"));
                                guard.stop = true;
                                work_cv_ref.notify_all();
                                done_cv_ref.notify_all();
                                return;
                            }
                            if guard.next_idx < guard.written_idx + effective_window {
                                if let Some(b) = guard.free_bufs.pop() {
                                    let idx = guard.next_idx;
                                    guard.next_idx += 1;
                                    break (idx, b);
                                }
                            }
                            guard = work_cv_ref.wait(guard).unwrap();
                        }
                    };

                    let start = band_idx as u16 * rows;
                    let end = height.min(start + rows);
                    let band_len = usize::from(end - start) * row_bytes;
                    buf.clear();
                    let reason = Rc::new(RefCell::new(None));
                    // Only band 0 emits the header and ICC profile. Later bands
                    // emit entropy and an EOI for the final stitching step.
                    let band_icc = if band_idx == 0 { Some(icc) } else { None };
                    let band_slice = if raw_buf.len() >= band_len {
                        let offset = u64::from(start) * row_bytes as u64;
                        if let Err(e) = read_at_all(input, &mut raw_buf[..band_len], offset) {
                            let mut guard = state_ref.lock().unwrap();
                            guard.err.get_or_insert_with(|| io_error(e, "encode"));
                            guard.stop = true;
                            guard.free_bufs.push(buf);
                            work_cv_ref.notify_all();
                            done_cv_ref.notify_all();
                            return;
                        }
                        Some(&raw_buf[..band_len])
                    } else {
                        None
                    };

                    let mut writer = BandWriter(&mut buf);
                    let encoded = encode_rows_with_band(
                        input, band_slice, &mut writer, p, start..end,
                        interval, cancel, reason, band_icc, &|_, _, _| {},
                    )
                    .and_then(|count| {
                        let scan = if band_idx == 0 {
                            fix_header(&mut buf, height, interval)?
                        } else if buf.ends_with(&[0xff, 0xd9]) {
                            0
                        } else {
                            return Err(err("ENCODE_FAILED", "encode"));
                        };
                        Ok((count, scan))
                    });

                    let mut guard = state_ref.lock().unwrap();
                    match encoded {
                        Ok((count, scan)) => {
                            guard.done.insert(band_idx, FinishedBand { bytes: buf, scan, clipped: count });
                            done_cv_ref.notify_one();
                        }
                        Err(e) => {
                            guard.err.get_or_insert(e);
                            guard.stop = true;
                            guard.free_bufs.push(buf);
                            work_cv_ref.notify_all();
                            done_cv_ref.notify_all();
                            return;
                        }
                    }
                }
            });
        }

        // Main thread writes finished bands strictly in order as soon as each completes,
        // overlapping disk writes with ongoing worker encoding and zero batch barriers.
        for expected in 0..total {
            let finished = {
                let mut guard = state.lock().unwrap();
                loop {
                    if let Some(e) = guard.err.take() {
                        guard.stop = true;
                        work_cv.notify_all();
                        return Err(e);
                    }
                    if cancel.load(Ordering::Relaxed) {
                        guard.stop = true;
                        work_cv.notify_all();
                        return Err(err("CANCELLED", "encode"));
                    }
                    if let Some(b) = guard.done.remove(&expected) {
                        break b;
                    }
                    guard = done_cv.wait(guard).unwrap();
                }
            };

            let write_band = (|| -> Result<()> {
                if expected != 0 {
                    let rst = 0xd0 + ((expected - 1) % 8) as u8;
                    out.write_all(&[0xff, rst]).map_err(|e| io_error(e, "encode"))?;
                }
                let begin = if expected == 0 { 0 } else { finished.scan };
                let end = finished.bytes.len() - if expected + 1 == total { 0 } else { 2 };
                out.write_all(&finished.bytes[begin..end]).map_err(|e| io_error(e, "encode"))?;
                Ok(())
            })();

            {
                let mut guard = state.lock().unwrap();
                guard.written_idx = expected + 1;
                guard.free_bufs.push(finished.bytes);
                if write_band.is_err() {
                    guard.stop = true;
                }
                work_cv.notify_all();
            }
            write_band?;
            clipped += finished.clipped;
            progress(((expected + 1) as u32 * u32::from(rows)).min(p.height), p.height, false);
        }
        Ok(())
    });

    // Return recycled Vecs to bands (useful if caller reuses bands, as in tests).
    let mut guard = state.into_inner().unwrap();
    for b in bands.iter_mut() {
        if let Some(buf) = guard.free_bufs.pop() {
            b.bytes = buf;
        }
    }
    write_res?;
    Ok(clipped)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jpeg_r_ceiling_matches_preclipped_source_and_rejects_invalid_input() {
        let path = std::env::temp_dir().join(format!("film-jpeg-ceiling-{}", std::process::id()));
        let cancel = AtomicBool::new(false);
        let mut p: ExportParams = serde_json::from_str(
            r#"{"width":517,"height":137,"quality":91,"format":"JPEG","sdrCeiling":0.75,
                "memoryBudgetMiB":128,"diskBudgetBytes":30000000}"#
        ).unwrap();
        let icc = crate::output_color::OutputColorSpace::Srgb.icc().unwrap();
        let mut samples: Vec<f32> = (0..p.width*p.height*3)
            .map(|i| (i % 997) as f32 / 256.0 - 0.25).collect();
        let run = |samples: &[f32], p: &ExportParams| {
            let raw: Vec<_> = samples.iter().flat_map(|s| s.to_le_bytes()).collect();
            std::fs::write(&path, raw).unwrap();
            let mut encoded = vec![];
            let count = encode_rows(&File::open(&path).unwrap(), &mut encoded, p, 0..p.height as u16, 0,
                &cancel, Rc::new(RefCell::new(None)), &icc, &|_,_,_| {})?;
            Ok::<_, CodecError>((encoded, count))
        };
        let fused = run(&samples, &p).unwrap();
        samples[0] = f32::INFINITY;
        assert!(run(&samples, &p).is_err());
        samples[0] = -0.25;
        for v in &mut samples { *v = v.min(0.75); }
        p.sdr_ceiling = None;
        let reference = run(&samples, &p).unwrap();
        assert_eq!(fused.1, reference.1);
        assert!(fused.0 == reference.0);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn restart_bands_match_serial_output_and_original_decoded_pixels() {
        let pool = rayon::ThreadPoolBuilder::new().num_threads(3).build().unwrap();
        let cancel = AtomicBool::new(false);
        let path = std::env::temp_dir().join(format!("film-jpeg-bands-{}", std::process::id()));
        let mut bands: Vec<_> = (0..3).map(|_| Band { bytes: vec![], raw: vec![0; MAX_PADDED_PIXELS * 12] }).collect();
        for (w, h, quality, space) in [
            (513, 579, 95, "sRGB"), // wrap RST7, partial MCU and final worker group
            (1024, 256, 85, "Display P3"),
            (4097, 69, 100, "Adobe RGB (1998)"),
            (16_384, 17, 1, "sRGB"),
        ] {
            let p = ExportParams {
                width: w, height: h, quality: Some(quality), format: "JPEG".into(),
                output_color_space: space.into(), sync_output: true, sdr_ceiling: None, budget: Budget::default(),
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
            let raw = usize::from(rows) * usize::from(width) * 12;
            for threads in 2..=WORKERS {
                let (workers, window) = limits(threads, raw);
                assert!((2..=threads).contains(&workers));
                assert!(window >= workers);
                assert!((threads + 2) * MIB + window * MAX_BAND_BYTES + workers * raw <= 32 * MIB);
            }
            assert!(rows >= 8 && rows % 8 == 0);
            assert_eq!(interval, width.div_ceil(8) * (rows / 8));
            assert!(usize::from(interval) * 64 <= MAX_PADDED_PIXELS);
        }
    }
}
