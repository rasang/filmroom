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

// Fixed 32 MiB allowance: 8 worker stacks, writer + metadata (2 MiB),
// sixteen normal outputs (6 MiB), and up to eight large outputs (16 MiB).
// A worker that needs an oversized buffer waits for that interval to be
// consumed before encoding again. Even reallocating all eight outputs at
// once fits, including the old allocations. No wait depends on a later
// interval, so incompressible frames cannot deadlock the ordered writer.
// The separate width*1024 allowance covers eight RGB32F rows and eight
// YCbCr rows per worker (8*8*(12+3) = 960 bytes per column, plus padding).
const INITIAL_BAND_CAPACITY: usize = 384 * 1024;
const READ_ROWS: usize = 8;
const _: () = assert!((WORKERS + 2) * MIB +
    WORKERS * (2 * INITIAL_BAND_CAPACITY + MAX_BAND_BYTES) <= 32 * MIB);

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

struct BandWriter(Vec<u8>);

impl Write for BandWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if buf.len() > MAX_BAND_BYTES - self.0.len() {
            return Err(io::Error::other("JPEG band limit"));
        }
        if buf.len() > self.0.capacity() - self.0.len() {
            self.0.try_reserve_exact(MAX_BAND_BYTES - self.0.len())
                .map_err(|_| io::Error::other("JPEG band allocation failed"))?;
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
    // Keep the original DRI and pread a whole MCU row at a time. Short
    // and truncated files remain recoverable read errors, never SIGBUS.
    let band_raw_bytes = READ_ROWS * p.width as usize * 12;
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

// Rayon waits for every scoped task during unwinding. Wake peers blocked on
// either condition variable if an encoder, writer or progress callback panics.
struct StopOnPanic<'a>(&'a Mutex<SharedState>, &'a Condvar, &'a Condvar);

impl Drop for StopOnPanic<'_> {
    fn drop(&mut self) {
        if std::thread::panicking() {
            let mut state = self.0.lock().unwrap_or_else(|e| e.into_inner());
            state.stop = true;
            state.err.get_or_insert_with(|| err("ENCODE_FAILED", "encode"));
            self.1.notify_all();
            self.2.notify_all();
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn encode(
    pool: &rayon::ThreadPool, bands: &mut [Band], input: &File, out: &mut impl Write,
    p: &ExportParams, cancel: &AtomicBool, icc: &[u8], progress: EncodeProgress<'_>,
) -> Result<u64> {
    let (rows, interval) = layout(p.width as u16);
    let height = p.height as u16;
    let total = usize::from(height.div_ceil(rows));
    let workers = bands.len().min(total).max(1);
    let window = (workers * 2).min(total);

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
        let _writer_guard = StopOnPanic(&state, &work_cv, &done_cv);
        for band in bands.iter_mut().take(workers) {
            let raw_buf = &mut band.raw;
            let state_ref = &state;
            let work_cv_ref = &work_cv;
            let done_cv_ref = &done_cv;
            s.spawn(move |_| {
                let _worker_guard = StopOnPanic(state_ref, work_cv_ref, done_cv_ref);
                let mut encoder = jpeg_encoder::RestartEncoder::new(
                    BandWriter(Vec::new()), p.quality.unwrap_or(95), interval,
                );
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
                    buf.clear();
                    let reason = Rc::new(RefCell::new(None));
                    // Only the first band needs an ICC profile and header.
                    // Later bands reuse the worker's quantizers and MCU planes.
                    encoder.writer_mut().0 = buf;
                    let encoded = if band_idx == 0 {
                        encode_rows(
                            input, encoder.writer_mut(), p, start..end, interval, cancel,
                            reason, icc, &|_, _, _| {},
                        )
                    } else {
                        encode_rows_with_scratch(
                            input, raw_buf, p, start..end, cancel, reason, &|_, _, _| {},
                            |rows| encoder.encode(rows),
                        )
                    };
                    let mut buf = std::mem::take(&mut encoder.writer_mut().0);
                    let oversized = buf.capacity() > INITIAL_BAND_CAPACITY;
                    let encoded = encoded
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
                            while oversized && guard.written_idx <= band_idx && !guard.stop {
                                guard = work_cv_ref.wait(guard).unwrap();
                            }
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
                // Surface initial write errors before the encoder finishes a
                // very compressible image entirely inside the 1 MiB buffer.
                if expected == 0 { out.flush().map_err(|e| io_error(e, "encode"))?; }
                Ok(())
            })();

            {
                let mut guard = state.lock().unwrap();
                guard.written_idx = expected + 1;
                if finished.bytes.capacity() > INITIAL_BAND_CAPACITY {
                    drop(finished.bytes);
                    let mut small = Vec::new();
                    if small.try_reserve_exact(INITIAL_BAND_CAPACITY).is_err() {
                        guard.stop = true;
                        work_cv.notify_all();
                        return Err(err("MEMORY_BUDGET", "encode"));
                    }
                    guard.free_bufs.push(small);
                } else {
                    guard.free_bufs.push(finished.bytes);
                }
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
        let pool = rayon::ThreadPoolBuilder::new().num_threads(WORKERS).build().unwrap();
        let cancel = AtomicBool::new(false);
        let path = std::env::temp_dir().join(format!("film-jpeg-bands-{}", std::process::id()));
        let mut bands: Vec<_> = (0..WORKERS).map(|_| Band {
            bytes: Vec::with_capacity(INITIAL_BAND_CAPACITY), raw: Vec::new(),
        }).collect();
        for (w, h, quality, space) in [
            (513, 579, 95, "sRGB"), // wrap RST7, partial MCU and final worker group
            (1024, 256, 85, "Display P3"),
            (4097, 69, 100, "Adobe RGB (1998)"),
            (16_384, 17, 1, "sRGB"),
            (8192, 265, 100, "sRGB"), // oversize buffers, wrap the 16-band window
        ] {
            let p = ExportParams {
                width: w, height: h, quality: Some(quality), format: "JPEG".into(),
                output_color_space: space.into(), sync_output: true, sdr_ceiling: None, budget: Budget::default(),
            };
            let icc = crate::output_color::OutputColorSpace::parse(space).unwrap().icc().unwrap();
            for b in &mut bands { b.raw.resize(READ_ROWS * w as usize * 12, 0); }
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
    fn blocked_workers_exit_on_flush_error_or_callback_panic() {
        struct BrokenFlush;
        impl Write for BrokenFlush {
            fn write(&mut self, data: &[u8]) -> io::Result<usize> { Ok(data.len()) }
            fn flush(&mut self) -> io::Result<()> {
                Err(io::Error::from_raw_os_error(libc::ENOSPC))
            }
        }
        let pool = rayon::ThreadPoolBuilder::new().num_threads(2).build().unwrap();
        let path = std::env::temp_dir().join(format!("film-jpeg-wakeup-{}", std::process::id()));
        let p = ExportParams {
            width: 512, height: 1153, quality: Some(95), format: "JPEG".into(),
            output_color_space: "sRGB".into(), sync_output: false, sdr_ceiling: None, budget: Budget::default(),
        };
        File::create(&path).unwrap().set_len(u64::from(p.width * p.height) * 12).unwrap();
        let input = File::open(&path).unwrap();
        std::fs::remove_file(path).unwrap();
        let cancel = AtomicBool::new(false);
        let icc = crate::output_color::OutputColorSpace::Srgb.icc().unwrap();
        let scratch = || (0..2).map(|_| Band {
            bytes: Vec::with_capacity(INITIAL_BAND_CAPACITY),
            raw: vec![0; READ_ROWS * p.width as usize * 12],
        }).collect::<Vec<_>>();
        let failure = encode(&pool, &mut scratch(), &input, &mut BrokenFlush, &p, &cancel,
            &icc, &|_, _, _| {}).unwrap_err();
        assert_eq!(failure.code, "NO_SPACE");
        #[cfg(panic = "unwind")]
        assert!(std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            encode(&pool, &mut scratch(), &input, &mut io::sink(), &p, &cancel, &icc,
                &|_, _, _| panic!("progress callback"))
        })).is_err());
        // The shared pool is usable immediately after both early exits.
        let result = encode(&pool, &mut scratch(), &input, &mut io::sink(), &p,
            &cancel, &icc, &|_, _, _| {}).unwrap();
        assert_eq!(result, 0);
    }

    #[test]
    fn all_parallel_layouts_fit_the_fixed_buffer_and_dri_limit() {
        for width in 512..=16_384 {
            let (rows, interval) = layout(width);
            let padded = usize::from(width).next_multiple_of(8);
            let input = READ_ROWS * usize::from(width) * 12;
            let planes = 8 * padded * 3;
            // Band zero uses an extra single-row input scratch.
            assert!(WORKERS * (input + planes) + usize::from(width) * 12
                <= usize::from(width) * 1024);
            assert!(rows >= 8 && rows % 8 == 0);
            assert_eq!(interval, width.div_ceil(8) * (rows / 8));
            assert!(usize::from(interval) * 64 <= MAX_PADDED_PIXELS);
        }
    }
}
