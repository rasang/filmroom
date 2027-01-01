//! One extra camera strip. One owner alone submits and fences GPU work.
//! The producer may fill a mapped primary or staging buffer. It never writes to the queue.
//! Its scoped lifetime ends before the stage cache can hold output tiles.
use super::{CancellationToken, DetailError, File, MIB, check_completion};
use spektrafilm_core::pipeline::FrontStripReader;
use spektrafilm_gpu::ExportInput;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    mpsc::sync_channel,
};

const MAX_PIXELS: u64 = 1024 * 1024;
const STACK_BYTES: usize = MIB / 2;
const CHUNK: usize = 512 * 1024; // f32 values (2 MiB)

pub(crate) fn admitted(cache: usize, empty: bool, pixels: u64) -> bool {
    // Current CPU+GPU strip remains in its tile envelope. Reserve a second
    // CPU input, one mapped upload and 1 MiB for stack and channel metadata.
    !cfg!(feature = "resource-audit")
        && empty
        && (1..=MAX_PIXELS).contains(&pixels)
        && pixels * 24 + MIB as u64 <= cache as u64
}

#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
struct MappedStripSource {
    ptr: *const u8,
    len: usize,
    released_bytes: std::sync::atomic::AtomicUsize,
}
#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
unsafe impl Send for MappedStripSource {}
#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
unsafe impl Sync for MappedStripSource {}
#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
impl MappedStripSource {
    fn try_map(source: &File, expected: u64) -> Option<Self> {
        use std::os::fd::AsRawFd;
        let meta = source.metadata().ok()?;
        if !meta.is_file() || expected == 0 || expected > isize::MAX as u64 || meta.len() != expected {
            return None;
        }
        let len = usize::try_from(expected).ok()?;
        let ptr = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                len,
                libc::PROT_READ,
                libc::MAP_PRIVATE,
                source.as_raw_fd(),
                0,
            )
        };
        if ptr == libc::MAP_FAILED || ptr.is_null() {
            return None;
        }
        unsafe {
            let _ = libc::madvise(ptr, len, libc::MADV_SEQUENTIAL);
        }
        Some(Self {
            ptr: ptr as *const u8,
            len,
            released_bytes: std::sync::atomic::AtomicUsize::new(0),
        })
    }

    fn as_slice(&self) -> &[u8] {
        unsafe { std::slice::from_raw_parts(self.ptr, self.len) }
    }

    fn release_before(&self, byte_offset: u64) {
        let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
        let page = if page > 0 { page as usize } else { 4096 };
        let end = usize::try_from(byte_offset).unwrap_or(self.len).min(self.len) & !(page - 1);
        let prev = self.released_bytes.load(Ordering::Relaxed);
        if end > prev {
            unsafe {
                let _ = libc::madvise(
                    self.ptr.add(prev) as *mut libc::c_void,
                    end - prev,
                    libc::MADV_DONTNEED,
                );
            }
            self.released_bytes.store(end, Ordering::Relaxed);
        }
    }
}
#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
impl Drop for MappedStripSource {
    fn drop(&mut self) {
        if !self.ptr.is_null() && self.len > 0 {
            unsafe {
                let _ = libc::madvise(self.ptr as *mut libc::c_void, self.len, libc::MADV_DONTNEED);
                let _ = libc::munmap(self.ptr as *mut libc::c_void, self.len);
            }
        }
    }
}

fn load(
    source: &File,
    mapped_bytes: Option<&[u8]>,
    gpu: Option<&spektrafilm_gpu::wgpu_backend::WgpuBackend>,
    full: [u32; 2],
    limit: u64,
    [x, y, w, h]: [u32; 4],
    mut data: Vec<f32>,
    check: impl Fn() -> Result<(), DetailError>,
) -> Result<ExportInput, DetailError> {
    check()?;
    let pixels = u64::from(w) * u64::from(h);
    let expected_bytes = u64::from(w)
        .checked_mul(u64::from(full[1]))
        .and_then(|v| v.checked_mul(12))
        .ok_or_else(|| DetailError::InvalidGeometry("Original camera strip".into()))?;
    if x != 0
        || w != full[0]
        || y.checked_add(h).is_none_or(|v| v > full[1])
        || pixels == 0
        || pixels > limit
        || limit > MAX_PIXELS
        || mapped_bytes.map_or_else(|| source.metadata().map(|m| m.len()), |s| Ok(s.len() as u64))? != expected_bytes
    {
        return Err(DetailError::InvalidGeometry("Original camera strip".into()));
    }
    if let (Some(bytes), Some(backend)) = (mapped_bytes, gpu) {
        let samples = bytemuck::try_cast_slice::<_, f32>(bytes)
            .map_err(|_| DetailError::InvalidGeometry("Unaligned camera strip".into()))?;
        let stride = w as usize * 3;
        let input = backend.preupload_export_rows(&samples[y as usize * stride..], stride,
            w as usize, h as usize, limit * 12)
            .ok_or_else(|| DetailError::InvalidGeometry("Original camera strip".into()))?;
        check()?;
        if !input.all_finite() {
            return Err(DetailError::Processing("GPU source is nonfinite".into()));
        }
        return Ok(input);
    }
    let len = pixels as usize * 3;
    if data.len() < len {
        data.try_reserve_exact(len - data.len())
            .map_err(|_| DetailError::Processing("Original camera strip allocation".into()))?;
    }
    if data.capacity() as u64 > limit * 3 {
        return Err(DetailError::MemoryPlanExceeded {
            required: data.capacity() * 4,
            budget: limit as usize * 12,
        });
    }
    data.resize(len, 0.);
    let start = u64::from(y) * u64::from(w) * 12;
    let input = ExportInput::try_fill_rows(data, CHUNK.try_into().unwrap(), |i, dst| {
        check()?;
        let offset = start + (i * CHUNK * 4) as u64;
        let bytes = bytemuck::cast_slice_mut(dst);
        if let Some(src_bytes) = mapped_bytes {
            let begin = usize::try_from(offset)
                .map_err(|_| DetailError::InvalidGeometry("Original camera strip".into()))?;
            let end = begin
                .checked_add(bytes.len())
                .ok_or_else(|| DetailError::InvalidGeometry("Original camera strip".into()))?;
            if end > src_bytes.len() {
                return Err(DetailError::InvalidGeometry("Original camera strip".into()));
            }
            bytes.copy_from_slice(&src_bytes[begin..end]);
            return Ok::<_, DetailError>(());
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::FileExt;
            source.read_exact_at(bytes, offset)?;
        }
        #[cfg(not(unix))]
        {
            use std::io::{Read, Seek, SeekFrom};
            let mut file = source;
            file.seek(SeekFrom::Start(offset))?;
            file.read_exact(bytes)?;
        }
        if cfg!(target_endian = "big") {
            for v in dst {
                *v = f32::from_bits(v.to_bits().swap_bytes());
            }
        }
        Ok::<_, DetailError>(())
    })?;
    check()?;
    if !input.all_finite() {
        return Err(DetailError::Processing("GPU source is nonfinite".into()));
    }
    Ok(input)
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Scans {
    Disabled,
    Once,
    MaximumThenCamera,
}

pub(crate) fn with_gpu_reader<T>(
    scans: Scans, source: &File, full: [u32; 2], limit: u64, cancel: &CancellationToken,
    backend: &spektrafilm_gpu::wgpu_backend::WgpuBackend,
    render: impl FnOnce(Option<&mut FrontStripReader<'_>>) -> T,
) -> Result<(T, u64), DetailError> {
    with_reader_impl(scans, source, full, limit, cancel, Some(backend),
        |input| backend.preupload_export(input), render)
}

#[cfg(test)]
pub(crate) fn with_reader<T>(
    scans: Scans,
    source: &File,
    full: [u32; 2],
    limit: u64,
    cancel: &CancellationToken,
    upload: impl Fn(ExportInput) -> ExportInput + Send,
    render: impl FnOnce(Option<&mut FrontStripReader<'_>>) -> T,
) -> Result<(T, u64), DetailError> {
    with_reader_impl(scans, source, full, limit, cancel, None, upload, render)
}

fn with_reader_impl<T>(
    scans: Scans,
    source: &File,
    full: [u32; 2],
    limit: u64,
    cancel: &CancellationToken,
    gpu: Option<&spektrafilm_gpu::wgpu_backend::WgpuBackend>,
    upload: impl Fn(ExportInput) -> ExportInput + Send,
    render: impl FnOnce(Option<&mut FrontStripReader<'_>>) -> T,
) -> Result<(T, u64), DetailError> {
    if scans == Scans::Disabled {
        return Ok((render(None), 0));
    }
    let stop = AtomicBool::new(false);
    let check = || {
        check_completion(cancel)?;
        if stop.load(Ordering::Acquire) {
            return Err(DetailError::Cancelled);
        }
        Ok(())
    };
    #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
    let mapped = u64::from(full[0])
        .checked_mul(u64::from(full[1]))
        .and_then(|v| v.checked_mul(12))
        .and_then(|bytes| MappedStripSource::try_map(source, bytes));
    #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
    let mapped_ref = mapped.as_ref();
    #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
    let mapped_bytes = mapped_ref.map(MappedStripSource::as_slice);
    #[cfg(not(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little")))]
    let mapped_bytes: Option<&[u8]> = None;
    std::thread::scope(|scope| {
        let (request, jobs) = sync_channel::<([u32; 4], Vec<f32>, bool)>(1);
        let (send, receive) = sync_channel(1);
        let worker = std::thread::Builder::new()
            .name("original-front".into())
            .stack_size(STACK_BYTES)
            .spawn_scoped(scope, move || {
                for (rect, storage, release_pages) in jobs {
                    let result = load(source, mapped_bytes, gpu, full, limit, rect, storage, check)
                        .map(|input| if mapped_bytes.is_some() && gpu.is_some() { input } else { upload(input) });
                    #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
                    if release_pages && result.is_ok() {
                        if let Some(m) = mapped_ref {
                            let end_byte = u64::from(rect[1].saturating_add(rect[3]))
                                .saturating_mul(u64::from(full[0]))
                                .saturating_mul(12);
                            m.release_before(end_byte);
                        }
                    }
                    #[cfg(not(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little")))]
                    let _ = release_pages;
                    let failed = result.is_err();
                    if send.send((rect, result)).is_err() || failed {
                        break;
                    }
                }
            });
        let Ok(worker) = worker else {
            return Ok((render(None), 0));
        };
        // On early GPU return or unwind, disconnect both ends and stop at the
        // next bounded read. No job or upload outlives the enclosing join.
        struct Stop<'a>(&'a AtomicBool);
        impl Drop for Stop<'_> {
            fn drop(&mut self) {
                self.0.store(true, Ordering::Release);
            }
        }
        let guard = Stop(&stop);
        let mut bytes = 0u64;
        let mut failure = None;
        let mut expected_y = 0;
        let mut first = None;
        let mut restart = scans == Scans::MaximumThenCamera;
        let mut next = |rect: [u32; 4], storage: Vec<f32>| -> Result<_, DetailError> {
            check()?;
            // The final strip never schedules a successor. Only after it
            // has been consumed can the boosted camera pass start, on the
            // exact same grid, with no buffer carried across the fence.
            if expected_y == full[1] && restart && first == Some(rect) && storage.capacity() == 0 {
                expected_y = 0;
                restart = false;
            }
            if rect[1] != expected_y || expected_y >= full[1] {
                return Err(DetailError::InvalidGeometry("Camera strip order".into()));
            }
            let release_pages = !restart;
            if expected_y == 0 {
                first = Some(rect);
                request
                    .send((rect, Vec::new(), release_pages))
                    .map_err(|_| DetailError::GpuExecutionFailed)?;
            }
            let (actual, loaded) = receive
                .recv()
                .map_err(|_| DetailError::GpuExecutionFailed)?;
            let input = loaded?;
            if actual != rect {
                return Err(DetailError::InvalidGeometry("Camera strip order".into()));
            }
            check()?;
            bytes += input.len() as u64 * 4;
            let [_, y, w, h] = rect;
            let y = y + h;
            expected_y = y;
            if y < full[1] {
                let next = [0, y, w, h.min(full[1] - y)];
                request
                    .send((next, storage, release_pages))
                    .map_err(|_| DetailError::GpuExecutionFailed)?;
            }
            Ok(input)
        };
        let result = render(Some(&mut |rect, storage| {
            // The first error is terminal. It may consume the only pending
            // response, so never wait for another job after rejecting it.
            if failure.is_some() {
                return None;
            }
            match next(rect, storage) {
                Ok(v) => Some(v),
                Err(e) => {
                    failure = Some(e);
                    None
                }
            }
        }));
        drop(guard);
        drop(request);
        drop(receive);
        let joined = worker.join();
        check_completion(cancel)?;
        joined.map_err(|_| DetailError::GpuExecutionFailed)?;
        if let Some(err) = failure {
            return Err(err);
        }
        Ok((result, bytes))
    })
}
