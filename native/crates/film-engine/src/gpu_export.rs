//! v41 approximate GPU export, with original-size geometry and bounded rectangular tiles.
//! CPU checkpoints retain their original namespace and are never reinterpreted.
use std::{fs::{self,File,OpenOptions},io::Write,path::{Path,PathBuf},time::Instant};
#[cfg(any(test, not(unix)))]
use std::io::{Read, Seek, SeekFrom};
use spektrafilm_core::{params::{GpuRenderMode, RuntimeParams},pipeline::{Pipeline, TileCore},profile::Profile};
use crate::{mobile::{EngineError,Result},streamed::{StreamedMetrics,StageMetrics},streamed_progress::{ProgressSink,GpuWorkProgress}};
use crate::checkpoint::{Checkpoints, Identity};
#[path = "gpu_combo.rs"]
mod combo;
#[cfg(test)]
#[path = "gpu_export_matrix.rs"]
mod export_matrix;

// Export ownership semantics are independent of the preview/detail protocol.
// Every export checkpoint, global-field/FilmLog reuse key, and reuse probe uses this ID.
const V9_ALGORITHM:&str="export-ae-owned-v2-resident-f32-psf6-cap64-fir256-grain-rms-v1-pchip-v1-cinestill4g-v1-donor-portra-v1-front-prepass-v3-disk-diffusion-v1-spatial-psf-v1-multiscale-default-v5";
pub(crate) const ALGORITHM:&str="export-ae-owned-v2-resident-f32-psf6-cap64-fir256-grain-rms-v1-pchip-v1-cinestill4g-v1-donor-portra-v1-front-prepass-v3-disk-diffusion-v1-spatial-psf-v1-multiscale-default-v6";
pub(crate) const GPU_CHECKPOINT_DIR: &str = "gpu-v41-approx-filmlog-ae-v10";
const V9_DIR: &str = "gpu-v41-approx-filmlog-ae-v9";
const PREVIOUS_GPU_CHECKPOINT_DIR: &str = "gpu-v41-approx-filmlog-ae-v6";
const PREVIOUS_GPU_ALGORITHM: &str = "export-ae-owned-v2-resident-f32-psf6-cap64-fir256-grain-rms-v1-pchip-v1-cinestill4g-v1-donor-portra-v1-front-prepass-v3-disk-diffusion-v1-spatial-psf-v1-multiscale-default-v2";
const LEGACY_GPU_CHECKPOINT_DIR: &str = "gpu-v41-approx-filmlog-ae-v4";
const LEGACY_GPU_ALGORITHM: &str = "export-ae-owned-v2-resident-f32-psf6-cap64-fir256-grain-rms-v1-cinestill4g-v1-donor-portra-v1-front-prepass-v3-disk-diffusion-v1-spatial-psf-v1";
const LEGACY_MULTISCALE_ALGORITHM: &str = "export-ae-owned-v2-resident-f32-psf6-cap64-fir256-grain-rms-v1-cinestill4g-v1-donor-portra-v1-front-prepass-v3-disk-diffusion-v1-spatial-psf-v1-multiscale-default-v1";
#[cfg(test)]
thread_local!{static CPU_FINISH:std::cell::Cell<bool>=const{std::cell::Cell::new(false)};
    static FORCE_DISK_DIFFUSION:std::cell::Cell<bool>=const{std::cell::Cell::new(false)};}
const FIXED_BYTES:u64=96*1024*1024;
use crate::adreno::{BAND_BYTES_PER_PIXEL, DONOR_SLOT_BYTES_PER_PIXEL};
#[derive(Clone,Copy,Debug)]
pub(crate) struct BandPlan {pub rows:u32,pub expanded_rows:u32,pub estimated_bytes:u64,pub whole:bool}
fn err(code:&'static str)->EngineError {EngineError::new(code,"GPU export could not complete within its validated contract")}
fn io(e:std::io::Error)->EngineError {EngineError::new(if e.kind()==std::io::ErrorKind::Interrupted{"CANCELLED"}else{"IO_ERROR"},"GPU spool operation failed")}
fn cancel(c:&mut impl FnMut()->bool)->Result<()> {if c(){Err(err("CANCELLED"))}else{Ok(())}}
/// Joint host/device/staging/driver estimate, not measured RSS. More budget
/// changes executable geometry; no MemAvailable override or minimum allocation.
pub(crate) fn band_plan(width:u32,height:u32,halo:u32,budget_mib:u32,binding:u64,fields:u64)->Result<BandPlan> {
    if width==0||height==0||!(128..=512).contains(&budget_mib){return Err(err("INVALID_BUDGET"));}
    let total=budget_mib as u64*1024*1024;
    let fixed=FIXED_BYTES.checked_add(fields).ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
    let row=width as u64*BAND_BYTES_PER_PIXEL;
    let available=total.checked_sub(fixed).ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
    let memory_rows=available/row;
    let binding_rows=binding.saturating_mul(9)/10/(width as u64*12);
    let fit=memory_rows.min(binding_rows).min(height as u64);
    // Small frames use one resident chain without artificial edge halos.
    if fit>=height as u64 {return Ok(BandPlan{rows:height,expanded_rows:height,estimated_bytes:fixed+row*height as u64,whole:true});}
    let pad=halo as u64*2;
    if memory_rows<=pad{return Err(err("GPU_MEMORY_BUDGET"));}
    if binding_rows<=pad{return Err(err("GPU_BINDING_LIMIT"));}
    let rows=(fit-pad).min(1024) as u32;
    if rows==0{return Err(err("GPU_MEMORY_BUDGET"));}
    let expanded=(rows as u64+pad).min(height as u64) as u32;
    Ok(BandPlan{rows,expanded_rows:expanded,estimated_bytes:fixed+row*expanded as u64,whole:false})
}
#[derive(Clone,Copy,Debug)]
pub(crate) struct TilePlan {pub width:u32,pub rows:u32,pub expanded_width:u32,pub expanded_rows:u32,pub estimated_bytes:u64,pub whole:bool}
/// Geometric work, not a calibrated time prediction. Compare full-image
/// expanded pixels first, then actual row IO calls, then dispatch count.
/// Whole-width/height candidates use the same budgets and no transposition.
#[derive(Clone,Copy,Debug,PartialEq,Eq,PartialOrd,Ord)]
struct TileCost { expanded_pixels:u64, row_io:u64, tiles:u64 }
fn tile_cost(width:u32,height:u32,halo:u32,core_w:u32,core_h:u32)->TileCost {
    fn expanded_axis(n:u32,core:u32,halo:u32)->u64 {
        // Each internal cut adds the clipped halo on both sides. Sum
        // the two arithmetic series in O(1), including the short last core.
        let (n, core, halo) = (u64::from(n), u64::from(core), u64::from(halo));
        let cuts = (n - 1) / core;
        let side = |first: u64| {
            let k = halo.saturating_sub(first).div_ceil(core).min(cuts);
            first * k + (k * k.saturating_sub(1) / 2) * core + (cuts - k) * halo
        };
        n + side(core) + side(n - cuts * core)
    }
    let nx=u64::from(width.div_ceil(core_w));let ny=u64::from(height.div_ceil(core_h));
    let sx=expanded_axis(width,core_w,halo);let sy=expanded_axis(height,core_h,halo);
    TileCost{expanded_pixels:sx*sy,row_io:nx*(sy+u64::from(height)),tiles:nx*ny}
}
/// Maximum live rectangular allocation, including both halo axes. All global
/// fields remain charged while every tile executes; storage is independently bounded.
pub(crate) fn tile_plan(width:u32,height:u32,halo:u32,budget_mib:u32,binding:u64,fields:u64)->Result<TilePlan> {
    if !(128..=512).contains(&budget_mib){return Err(err("INVALID_BUDGET"));}
    plan_rectangles(width,height,halo,budget_mib,binding,fields,u64::MAX)
}
pub(crate) const ZOOM_DISPATCH_PIXELS:u64=1024*1024;
/// Larger envelopes cover the whole zoom input and output. Keep each
/// dispatch at most 1 MP, including its halo, so foreground work can preempt.
pub(crate) fn zoom_tile_plan(width:u32,height:u32,halo:u32,budget_mib:u32,binding:u64,fields:u64)->Result<TilePlan> {
    if !crate::mobile::refined::extended_budget(budget_mib) ||
        width.max(height)>crate::mobile::refined::ZOOM_MAX_EDGE {return Err(err("INVALID_BUDGET"));}
    plan_rectangles(width,height,halo,budget_mib,binding,fields,ZOOM_DISPATCH_PIXELS)
}
/// The original-grid preview owns only a rectangle. Keep the same 60 B/px
/// allowance for its input/output and scanner scratch as the whole-frame
/// preview, in addition to the shared GPU envelope and global field charge.
pub(crate) fn original_tile_plan(width:u32,height:u32,halo:u32,budget_mib:u32,binding:u64,fields:u64)->Result<TilePlan> {
    if !(128..=512).contains(&budget_mib) {return Err(err("INVALID_BUDGET"));}
    let available=(u64::from(budget_mib)<<20).checked_sub(FIXED_BYTES)
        .and_then(|n|n.checked_sub(fields)).ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
    let limit=(available/(BAND_BYTES_PER_PIXEL+60)).min(ZOOM_DISPATCH_PIXELS)
        .min(u64::from(width)*u64::from(height));
    plan_rectangles(width,height,halo,budget_mib,binding,fields+60*limit,limit)
}
/// Secondary original patches only. Neither the full-frame zoom plan nor
/// the proof/prepass may borrow these extra pixels. The resident field has
/// already been measured, and the 60 B/px preview reserve remains in force.
pub(crate) fn original_patch_budget(budget_mib:u32,binding:u64,fields:u64)->Option<(usize,u64)> {
    if !(128..=512).contains(&budget_mib) {return None;}
    let fixed=FIXED_BYTES.checked_add(fields)?;
    let available=(u64::from(budget_mib)<<20).checked_sub(fixed)?;
    let per_pixel=BAND_BYTES_PER_PIXEL+60;
    let pixels=(available/per_pixel).min(binding.saturating_mul(9)/10/12)
        .min(spektrafilm_gpu::ORIGINAL_PATCH_PIXELS);
    (pixels>ZOOM_DISPATCH_PIXELS).then_some((pixels as usize,fixed+pixels*per_pixel))
}
fn plan_rectangles(width:u32,height:u32,halo:u32,budget_mib:u32,binding:u64,fields:u64,dispatch_limit:u64)->Result<TilePlan> {
    if width==0||height==0||width>40000||height>40000{return Err(err("INVALID_BUDGET"));}
    let fixed=FIXED_BYTES.checked_add(fields).ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
    let available=(budget_mib as u64*1024*1024).checked_sub(fixed).ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
    let memory_pixels=available/BAND_BYTES_PER_PIXEL;
    let binding_pixels=binding.saturating_mul(9)/10/12;
    let pixels=memory_pixels.min(binding_pixels).min(dispatch_limit);
    if width as u64*height as u64<=pixels{return Ok(TilePlan{width,rows:height,expanded_width:width,expanded_rows:height,estimated_bytes:fixed+width as u64*height as u64*BAND_BYTES_PER_PIXEL,whole:true});}
    let pad=halo as u64*2;
    let mut best:Option<TilePlan>=None;
    // Only an entire axis may exceed the interactive batch limit.
    for core_w in (1..=width.min(1024)).chain((width>1024).then_some(width)) {
        let ew=(core_w as u64+pad).min(width as u64);
        let max_h=(pixels/ew).min(height as u64);
        let core_h=if max_h==height as u64{height as u64}else{max_h.saturating_sub(pad).min(1024)};
        if core_h==0{continue;}
        let eh=(core_h+pad).min(height as u64);
        let candidate=TilePlan{width:core_w,rows:core_h as u32,expanded_width:ew as u32,expanded_rows:eh as u32,estimated_bytes:fixed+ew*eh*BAND_BYTES_PER_PIXEL,whole:false};
        if best.map_or(true,|b|tile_cost(width,height,halo,candidate.width,candidate.rows)<tile_cost(width,height,halo,b.width,b.rows)){best=Some(candidate);}
    }
    best.ok_or_else(||err(if binding_pixels<memory_pixels{"GPU_BINDING_LIMIT"}else{"GPU_MEMORY_BUDGET"}))
}
struct OutputGuard {path:PathBuf,keep:bool}
impl Drop for OutputGuard {fn drop(&mut self){if !self.keep {let _=fs::remove_file(&self.path);if let Some(path)=crate::scan_preview::path(&self.path){let _=fs::remove_file(&path);let _=fs::remove_file(path.with_extension("png.tmp"));}}}}
/// Like a normal tiled render, this writes one private, exclusive job file.
/// It is handed to the encoder only after sync and verification. Requiring a
/// second hard link here would make copy-only filesystems unable to resume.
fn restore_output(checkpoint:&Checkpoints, output:&Path, cancelled:&mut impl FnMut()->bool)->Result<()> {
    cancel(cancelled)?;
    let mut file = OpenOptions::new().write(true).create_new(true).open(output).map_err(io)?;
    // Never unlink an existing destination or an unrelated preview on error.
    struct Pending<'a>(Option<&'a Path>);
    impl Drop for Pending<'_> {
        fn drop(&mut self) {
            if let Some(path) = self.0 { let _ = fs::remove_file(path); }
        }
    }
    let mut owned = Pending(Some(output));
    checkpoint.restore_output_into(&mut file, cancelled).map_err(io)?;
    cancel(cancelled)?;
    owned.0 = None;
    Ok(())
}
/// Optional work must not make the authoritative cold render more expensive.
/// This is geometric work, not a latency claim; require no increase in expanded
/// pixels, row IO, or dispatches rather than a tolerance that hides tiny tiles.
fn optional_plan_admitted(width:u32,height:u32,halo:u32,base:TilePlan,candidate:TilePlan)->bool {
    let a=tile_cost(width,height,halo,base.width,base.rows);
    let b=tile_cost(width,height,halo,candidate.width,candidate.rows);
    b.expanded_pixels<=a.expanded_pixels && b.row_io<=a.row_io && b.tiles<=a.tiles
}
/// Only an authenticated hit skips an entire prefix. Allow up to 12.5%
/// extra suffix work in that case. A miss keeps its original suffix grid.
fn hit_work_is_bounded(width:u32,height:u32,halo:u32,base:TilePlan,hit:TilePlan)->bool {
    let a=tile_cost(width,height,halo,base.width,base.rows);
    let b=tile_cost(width,height,halo,hit.width,hit.rows);
    b.expanded_pixels*8<=a.expanded_pixels*9 && b.row_io*8<=a.row_io*9 && b.tiles*8<=a.tiles*9
}
/// Explicit source row stride; only the requested rectangle is materialized.
fn read_rect(path:&Path,full_width:u32,full_height:u32,x:u32,y:u32,width:u32,height:u32)->Result<Vec<f32>> {
    Ok(read_tile(path, full_width, full_height, [x,y,width,height], Vec::new())?.into_pixels())
}

fn cache_read_error(e: std::io::Error) -> EngineError {
    if e.kind() == std::io::ErrorKind::Interrupted { io(e) } else { err("FILMLOG_CACHE_CORRUPT") }
}

#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
struct MappedSource {
    ptr: *const u8,
    len: usize,
}
#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
unsafe impl Send for MappedSource {}
#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
unsafe impl Sync for MappedSource {}
#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
impl Drop for MappedSource {
    fn drop(&mut self) {
        if !self.ptr.is_null() && self.len > 0 {
            unsafe {
                let _ = libc::madvise(self.ptr as *mut libc::c_void, self.len, libc::MADV_DONTNEED);
                let _ = libc::munmap(self.ptr as *mut libc::c_void, self.len);
            }
        }
    }
}

/// Keeps the immutable source descriptor (and optional read-only mmap) open
/// across an entire tiled pass so workers never repeat File::open/metadata or
/// issue ~100k tiny pread syscalls per 50MP export.
struct ExportSourceReader {
    // Drop mapped region BEFORE closing the pinned file descriptor.
    #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
    mapped: Option<MappedSource>,
    file: File,
    full_width: u32,
    full_height: u32,
    #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
    released_bytes: std::sync::atomic::AtomicUsize,
}

impl ExportSourceReader {
    fn open(path: &Path, full_width: u32, full_height: u32) -> Result<Self> {
        let file = File::open(path).map_err(io)?;
        let expected = (u64::from(full_width) * u64::from(full_height))
            .checked_mul(12)
            .ok_or_else(|| err("INVALID_OUTPUT_SHAPE"))?;
        let meta = file.metadata().map_err(io)?;
        if !meta.is_file() || meta.len() != expected {
            return Err(err("INVALID_PIXELS"));
        }
        #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
        let mapped = if expected > 0 && expected <= isize::MAX as u64 {
            use std::os::fd::AsRawFd;
            let len = expected as usize;
            let ptr = unsafe {
                libc::mmap(
                    std::ptr::null_mut(),
                    len,
                    libc::PROT_READ,
                    libc::MAP_PRIVATE,
                    file.as_raw_fd(),
                    0,
                )
            };
            if ptr == libc::MAP_FAILED || ptr.is_null() {
                None
            } else if (ptr as usize) % std::mem::align_of::<f32>() != 0 {
                unsafe { libc::munmap(ptr, len) };
                None
            } else {
                Some(MappedSource { ptr: ptr as *const u8, len })
            }
        } else {
            None
        };
        Ok(Self {
            #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
            mapped,
            file,
            full_width,
            full_height,
            #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
            released_bytes: std::sync::atomic::AtomicUsize::new(0),
        })
    }

    /// Release OS page-cache pages strictly above `keep_from_row` and advise
    /// prefetch on `[keep_from_row .. prefetch_end_row)`. Safe to call between
    /// tile rows once no active reader accesses rows `< keep_from_row`.
    fn advise_row_band(&self, keep_from_row: u32, prefetch_end_row: u32) {
        #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
        if let Some(m) = self.mapped.as_ref() {
            let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
            let page = if page > 0 { page as usize } else { 4096 };
            let row_bytes = self.full_width as usize * 12;
            let drop_end = (keep_from_row as usize * row_bytes) & !(page - 1);
            let prev = self.released_bytes.load(std::sync::atomic::Ordering::Relaxed);
            if drop_end > prev && drop_end <= m.len {
                unsafe {
                    let _ = libc::madvise(
                        m.ptr.add(prev) as *mut libc::c_void,
                        drop_end - prev,
                        libc::MADV_DONTNEED,
                    );
                }
                self.released_bytes.store(drop_end, std::sync::atomic::Ordering::Relaxed);
            }
            let pref_start = (keep_from_row as usize * row_bytes) & !(page - 1);
            let pref_end = (prefetch_end_row.min(self.full_height) as usize * row_bytes).min(m.len);
            if pref_end > pref_start {
                unsafe {
                    let _ = libc::madvise(
                        m.ptr.add(pref_start) as *mut libc::c_void,
                        pref_end - pref_start,
                        libc::MADV_WILLNEED,
                    );
                }
            }
        }
        #[cfg(not(all(unix, not(feature = "resource-audit"), target_endian = "little")))]
        let _ = (keep_from_row, prefetch_end_row);
    }

    /// For immutable leased spools the only CPU read is the row copy
    /// directly into mapped GPU memory. A verified cache hit must still
    /// pass its row proofs and never enters this path.
    /// The boundary belongs immediately before upload. A file mapping
    /// has no intermediate read, so its row copy is part of MAP_WRITE.
    fn prepare(&self, rect: [u32; 4], spare: Vec<f32>,
        upload: Option<(&spektrafilm_gpu::wgpu_backend::WgpuBackend, u64)>,
    ) -> Result<(spektrafilm_gpu::ExportInput, Instant)> {
        #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
        if let (Some(m), Some((gpu, minimum))) = (self.mapped.as_ref(), upload) {
            let [x, y, w, h] = rect;
            if w == 0 || h == 0 || x.checked_add(w).is_none_or(|n| n > self.full_width)
                || y.checked_add(h).is_none_or(|n| n > self.full_height) {
                return Err(err("INVALID_OUTPUT_SHAPE"));
            }
            let stride = self.full_width as usize * 3;
            let start = y as usize * stride + x as usize * 3;
            // Size, alignment and lifetime were checked at open.
            let data = unsafe { std::slice::from_raw_parts(m.ptr.cast::<f32>(), m.len / 4) };
            // File-backed input has no private CPU plane. Release any
            // previous spare before lending that space to MAP_WRITE.
            drop(spare);
            let fetched = Instant::now();
            let input = gpu.preupload_export_file_rows(&data[start..], stride, w as usize, h as usize, minimum)
                .ok_or_else(|| err("INVALID_OUTPUT_SHAPE"))?;
            if !input.all_finite() { return Err(err("INVALID_PIXELS")); }
            return Ok((input, fetched));
        }
        let started = Instant::now();
        let mut input = self.read_tile(rect, spare)?;
        let fetched = Instant::now();
        input.source_io_ms = ms(started, fetched);
        let input = match upload {
            Some((gpu, min)) => gpu.preupload_export_sized(input, min),
            None => input,
        };
        Ok((input, fetched))
    }

    fn read_tile(&self, rect: [u32; 4], mut values: Vec<f32>) -> Result<spektrafilm_gpu::ExportInput> {
        let [x, y, width, height] = rect;
        let (full_width, full_height) = (self.full_width, self.full_height);
        if width == 0
            || height == 0
            || x.checked_add(width).is_none_or(|n| n > full_width)
            || y.checked_add(height).is_none_or(|n| n > full_height)
        {
            return Err(err("INVALID_OUTPUT_SHAPE"));
        }
        let len = (width as usize)
            .checked_mul(height as usize)
            .and_then(|n| n.checked_mul(3))
            .ok_or_else(|| err("GPU_MEMORY_BUDGET"))?;
        // Keep two bounded allocations in rotation. Every byte is overwritten
        // before use. On growth, release the old allocation before reserving.
        if values.capacity() < len {
            values = Vec::new();
            values.try_reserve_exact(len).map_err(|_| err("GPU_MEMORY_BUDGET"))?;
        }
        values.resize(len, 0.);
        // RESOURCE_PROBE_BEGIN
        #[cfg(feature = "resource-audit")]
        crate::resource_probe::observe_vec("export_read_rect_f32", &values);
        // RESOURCE_PROBE_END
        let stride = std::num::NonZeroUsize::new(width as usize * 3)
            .ok_or_else(|| err("INVALID_OUTPUT_SHAPE"))?;

        #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
        if let Some(m) = self.mapped.as_ref() {
            // SAFETY: mmap returns a page-aligned (hence >=4-byte aligned) pointer
            // and m.len == full_width * full_height * 12 is a multiple of 4.
            let floats = unsafe { std::slice::from_raw_parts(m.ptr as *const f32, m.len / 4) };
            let full_stride = full_width as usize * 3;
            let row_offset = x as usize * 3;
            let input = spektrafilm_gpu::ExportInput::par_fill_rows(values, stride, |i, row| {
                let base = (y as usize + i) * full_stride + row_offset;
                row.copy_from_slice(&floats[base..base + row.len()]);
            });
            if !input.all_finite() {
                return Err(err("INVALID_PIXELS"));
            }
            return Ok(input);
        }

        let input = if width == full_width {
            let pos = u64::from(y) * u64::from(full_width) * 12;
            #[cfg(unix)]
            {
                let dst = bytemuck::cast_slice_mut(&mut values);
                std::os::unix::fs::FileExt::read_exact_at(&self.file, dst, pos).map_err(io)?;
            }
            #[cfg(not(unix))]
            {
                let mut f = &self.file;
                f.seek(SeekFrom::Start(pos)).map_err(io)?;
                f.read_exact(bytemuck::cast_slice_mut(&mut values)).map_err(io)?;
            }
            #[cfg(target_endian = "big")]
            for v in &mut values {
                *v = f32::from_bits(v.to_bits().swap_bytes());
            }
            spektrafilm_gpu::ExportInput::from(values)
        } else {
            spektrafilm_gpu::ExportInput::try_fill_rows(values, stride, |i, row| {
                let pos = ((u64::from(y) + i as u64) * u64::from(full_width) + u64::from(x)) * 12;
                let dst = bytemuck::cast_slice_mut(row);
                #[cfg(unix)]
                std::os::unix::fs::FileExt::read_exact_at(&self.file, dst, pos).map_err(io)?;
                #[cfg(not(unix))]
                {
                    let mut f = &self.file;
                    f.seek(SeekFrom::Start(pos)).map_err(io)?;
                    f.read_exact(dst).map_err(io)?;
                }
                #[cfg(target_endian = "big")]
                for v in row {
                    *v = f32::from_bits(v.to_bits().swap_bytes());
                }
                Ok::<_, EngineError>(())
            })?
        };
        if !input.all_finite() {
            return Err(err("INVALID_PIXELS"));
        }
        Ok(input)
    }
}

/// The descriptor is kept until the durability barrier even when the
/// writable mapping was already dropped. Positioned I/O is the fallback
/// for unsupported filesystems, small exports and audit builds.
struct ExportOutputWriter {
    #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
    mapped: Option<crate::spool_map::SpoolMap<true>>,
    file: File,
}

// A private, full-size spool with wide writes benefits from avoiding a
// first shared write fault on each page. Keep the mapping for short rows,
// small files and synchronous passes. The durability barrier is unchanged.
fn prefer_positioned(async_writer: bool, width: u32, height: u32, core_width: u32) -> bool {
    async_writer && core_width >= 768 && u64::from(width) * u64::from(height) >= 4 * 1024 * 1024
}

impl ExportOutputWriter {
    #[cfg(test)]
    fn create(path: &Path, width: u32, height: u32, preallocate_len: bool) -> Result<Self> {
        Self::open(path, width, height, preallocate_len, false)
    }

    fn is_mapped(&self) -> bool {
        #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
        { self.mapped.is_some() }
        #[cfg(not(all(unix, target_endian = "little", not(feature = "resource-audit"))))]
        { false }
    }

    fn open(path: &Path, width: u32, height: u32, preallocate_len: bool, _positioned: bool) -> Result<Self> {
        let total_bytes = (u64::from(width) * u64::from(height))
            .checked_mul(12)
            .ok_or_else(|| err("INVALID_OUTPUT_SHAPE"))?;
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .open(path)
            .map_err(io)?;
        let mut guard = OutputGuard { path: path.to_owned(), keep: false };
        #[cfg(all(any(target_os = "linux", target_os = "android"), not(feature = "resource-audit"), target_endian = "little"))]
        let allocated = if total_bytes > 0 && total_bytes <= libc::off_t::MAX as u64 {
            use std::os::fd::AsRawFd;
            unsafe { libc::fallocate(file.as_raw_fd(), 0, 0, total_bytes as libc::off_t) == 0 }
        } else {
            false
        };
        #[cfg(not(all(any(target_os = "linux", target_os = "android"), not(feature = "resource-audit"), target_endian = "little")))]
        let allocated = false;
        if preallocate_len && !allocated {
            file.set_len(total_bytes).map_err(io)?;
        }
        #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
        let mapped = if allocated && !_positioned {
            // create_new, exclusive ownership and successful fallocate.
            unsafe { crate::spool_map::SpoolMap::open(&file, total_bytes) }
        } else { None };
        guard.keep = true;
        Ok(Self {
            #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
            mapped,
            file,
        })
    }

    fn retire_rows(&mut self, _end: u32, _width: u32) {
        #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
        if let Some(map) = &mut self.mapped {
            map.retire(u64::from(_end) * u64::from(_width) * 12);
        }
    }

    fn write_at(&mut self, bytes: &[u8], offset: u64) -> Result<()> {
        #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
        if let Some(map) = &mut self.mapped {
            return map.write(offset, bytes).map_err(io);
        }
        #[cfg(unix)]
        std::os::unix::fs::FileExt::write_all_at(&self.file, bytes, offset).map_err(io)?;
        #[cfg(not(unix))]
        {
            let mut file = &self.file;
            file.seek(SeekFrom::Start(offset)).map_err(io)?;
            file.write_all(bytes).map_err(io)?;
        }
        Ok(())
    }

    fn into_file(mut self) -> Result<File> {
        self.file.flush().map_err(io)?;
        Ok(self.file)
    }
}

fn read_tile(path: &Path, full_width: u32, full_height: u32, rect: [u32; 4],
             values: Vec<f32>) -> Result<spektrafilm_gpu::ExportInput> {
    ExportSourceReader::open(path, full_width, full_height)?.read_tile(rect, values)
}
#[allow(clippy::too_many_arguments)]
fn write_core(out:&mut ExportOutputWriter,rendered:&spektrafilm_math::image::ImageBuf,full_width:u32,left:u32,top:u32,x:u32,y:u32,right:u32,end:u32,exposure:f64,cancelled:&mut impl FnMut()->bool,mut proof:Option<&mut crate::film_log_reuse::Lease<'_>>,mut sampler:Option<&mut crate::scan_preview::TileSampler>)->Result<u64>{
    if x<left||y<top||right<=x||end<=y||right>full_width||right-left>rendered.width||end-top>rendered.height||rendered.data.len()!=rendered.width as usize*rendered.height as usize*3{return Err(err("INVALID_OUTPUT_SHAPE"));}
    // RESOURCE_PROBE_BEGIN
    #[cfg(feature="resource-audit")]
    crate::resource_probe::observe_vec("export_rendered_scalar", &rendered.data);
    // RESOURCE_PROBE_END
    // One converted row, with explicit source/destination strides.
    let row_len=(right-x) as usize*3;
    let mut line=vec![0f32;row_len];
    let mut written=0;
    for row in y..end {
        cancel(cancelled)?;
        let begin=(((row-top)as usize*rendered.width as usize)+(x-left)as usize)*3;
        for (target,&v) in line.iter_mut().zip(&rendered.data[begin..begin+row_len]) {
            *target=(v as f64*exposure) as f32;
        }
        if !line.iter().all(|v|v.is_finite()) {return Err(err("NONFINITE_OUTPUT"));}
        if let Some(s)=sampler.as_deref_mut() { s.capture_f32(x, row, right - x, 1, &line); }
        #[cfg(target_endian="big")]
        for v in &mut line {*v=f32::from_bits(v.to_bits().swap_bytes());}
        let bytes=bytemuck::cast_slice(&line);
        let offset=(row as u64*full_width as u64+x as u64)*12;
        out.write_at(bytes, offset)?;
        written+=bytes.len() as u64;
        if let Some(proof)=proof.as_deref_mut(){proof.record(x,row,bytes);}
    }
    if right == full_width { out.retire_rows(end, full_width); }
    Ok(written)
}
fn metric(width:u32,height:u32,budget:u32,start:Instant,setup:f64,ev:Option<f32>,gpu:crate::adreno::GpuDiagnostics,plan:TilePlan,read:u64,written:u64,stages:Vec<StageMetrics>)->StreamedMetrics {
    StreamedMetrics{export_execution:None,metered_ev:ev,gpu,width,height,pixel_count:width as u64*height as u64,memory_budget_mi_b:budget,elapsed_ms:start.elapsed().as_secs_f64()*1000.,setup_ms:setup,estimated_scratch_bytes:0,peak_logical_scratch_bytes:0,spatial_peak_explicit_buffer_bytes:plan.estimated_bytes,spatial_bytes_read:read,spatial_bytes_written:written,spatial_pass_count:0,pointwise_chunk_rows:plan.rows,gpu_tiles:Some(crate::streamed::GpuTileMetrics{core_width:plan.width,core_height:plan.rows,expanded_width:plan.expanded_width,expanded_height:plan.expanded_rows}),lut_storage_bytes:0,stages,algorithm:ALGORITHM,grain_mode:"v41-approximate-global-coordinate-grain",memory_policy:"Conservative joint host/device/staging/driver estimate; 272B/expanded pixel + 96MiB + retained global diffusion fields; budget determines actual rectangular tile geometry",committed_output_path:None}
}
#[allow(clippy::too_many_arguments)]
fn global_fields_configuration(params:&RuntimeParams,film:&str,paper:&str,ev:Option<f32>,pitch:f32,
    backend:usize,adapter:&str,plan:TilePlan,front:TilePlan)->Option<String> {
    serde_json::to_string(&("full-source-global-fields-v1",ALGORITHM,film,paper,params,
        ev,pitch.to_bits(),backend,adapter,plan.width,plan.rows,front.width,front.rows)).ok()
}

#[allow(clippy::too_many_arguments)]
fn film_log_configuration(pipe:&Pipeline,fields:Option<&spektrafilm_core::pipeline::DiffusionScatteredFields>,
    ev:Option<f32>,pitch:f32,backend:usize,adapter:&str,prefix:TilePlan,prepass:TilePlan,prefix_halo:u32,cancelled:&mut impl FnMut()->bool)->Option<String> {
    // The enclosing checkpoint Identity already binds current verified source,
    // dimensions and complete engine-data contents, independently of this key.
    let prefix_key=pipe.gpu_film_log_prefix_key("export-checkpoint-data-v1")?;
    let mut hash=crate::checkpoint::Sha256::new();
    hash.update(b"actual-prefix-global-fields-v1");
    if fields.is_some_and(|f|f.has_disk_backing()){return None;}
    let highlight=fields.and_then(|f|f.highlight_max_raw);
    hash.update(&u32::from(highlight.is_some()).to_le_bytes());
    if let Some(v)=highlight{if !v.is_finite(){return None;}hash.update(&v.to_bits().to_le_bytes());}
    if let Some(camera)=fields.and_then(|f|f.camera.as_ref()) {
        if camera.crop.is_some()||!camera.p_s.is_finite(){return None;}
        hash.update(&[1]);
        for v in [camera.small_w,camera.small_h,camera.d,camera.p_s.to_bits()]{hash.update(&v.to_le_bytes());}
        hash.update(&(camera.field.len()as u64).to_le_bytes());
        for chunk in camera.field.chunks(4096){if cancelled(){return None;}for value in chunk{if !value.is_finite(){return None;}hash.update(&value.to_bits().to_le_bytes());}}
    }else{hash.update(&[0]);}
    serde_json::to_string(&("split-filmlog-reuse-v1",ALGORITHM,prefix_key,hash.finish(),
        ev.map(f32::to_bits),pitch.to_bits(),backend,adapter,
        (prefix.width,prefix.rows,prefix.expanded_width,prefix.expanded_rows,prefix_halo),
        (prepass.width,prepass.rows,prepass.expanded_width,prepass.expanded_rows))).ok()
}

#[derive(Clone,Copy,PartialEq,Eq)]
enum TilePhase { Full, FilmLog, FromFilmLog, ScatteredRaw, PostHalationRaw }
fn tile_count(width:u32,height:u32,plan:TilePlan)->u32 {width.div_ceil(plan.width)*height.div_ceil(plan.rows)}
// Every attempt owns its own spool. A crashed attempt must not poison a later
// retry, and create_new remains the final no-clobber authority.
fn film_log_attempt_path(output:&Path)->PathBuf {
    use std::sync::atomic::{AtomicU64,Ordering};
    static NEXT:AtomicU64=AtomicU64::new(0);
    let stamp=std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
    output.with_extension(format!("gpu-film-log-{}-{stamp}-{}.rgb",std::process::id(),NEXT.fetch_add(1,Ordering::Relaxed)))
}
// Export decides whether to build separate fields at peak construction
// memory. Once that happens the output stays tiled, even when the retained
// fields and main pass would fit in a single rectangle.
fn whole_resident(width: u32, height: u32, budget: u32, binding: u64, construction: u64) -> bool {
    let pixels = u64::from(width) * u64::from(height);
    let available = (u64::from(budget) << 20)
        .saturating_sub(FIXED_BYTES).saturating_sub(construction);
    pixels <= available / BAND_BYTES_PER_PIXEL && pixels <= binding.saturating_mul(9) / 10 / 12
}

/// Reconstruct the full image endpoints, independently of the smaller
/// viewport. Whole resident exports use CPU gamut. A tiled chain can
/// finish on device even without splitting off a FilmLog prefix.
#[derive(Default)]
pub(crate) struct OriginalEndpoints {
    pub device_gamut: bool,
    pub resident: bool,
    pub physical_log: bool,
}

pub(crate) fn original_endpoints(pipe: &Pipeline, width: u32, height: u32,
    pitch: f32, budget: u32, binding: u64, fields: u64) -> OriginalEndpoints {
    let halo = pipe.banded_halo_pixels(pitch);
    let full = tile_plan(width, height, halo, budget, binding, fields);
    let resident = pipe.gpu_diffusion_working_bytes(width, height)
        .is_some_and(|peak| whole_resident(width, height, budget, binding, peak));
    let device_gamut = !resident && pipe.can_finish_export_on_device()
        && !pipe.film.is_omitted() && !pipe.print.is_omitted();
    let physical_log = choose_main_split(width, height, halo, &full, None).unwrap_or(false)
        && pipe.gpu_physical_components(width, height).is_some_and(|(components,_,_)| {
            let prefix_halo = pipe.gpu_scattered_raw_halo(width, height);
            tile_plan(width, height, prefix_halo, budget, binding, fields).is_ok_and(|plan| {
                let pixels = u64::from(plan.expanded_width) * u64::from(plan.expanded_rows);
                crate::gpu_spatial::bands::Bands::plan(width, height, &components, pixels,
                    !pipe.params.gpu_render_mode.is_reference()).is_some()
            })
        });
    OriginalEndpoints { device_gamut, physical_log, resident }
}

fn split_is_worthwhile(width:u32,height:u32,halo:u32,plan:TilePlan)->bool {
    !plan.whole && halo>=64 && tile_count(width,height,plan)>=64
}
// A full-chain capacity failure may be resolved by splitting; invalid input
// and other failures must propagate, as must a forced full-chain failure.
fn choose_main_split(width:u32,height:u32,halo:u32,full:&Result<TilePlan>,forced:Option<bool>)->Result<bool> {
    match full {
        Ok(plan)=>Ok(forced.unwrap_or_else(||split_is_worthwhile(width,height,halo,*plan))),
        Err(e) if matches!(e.code,"GPU_MEMORY_BUDGET"|"GPU_BINDING_LIMIT")&&forced!=Some(false)=>Ok(true),
        Err(e)=>Err(err(e.code)),
    }
}
// Preserve raw phase pixels while display progress spans all main tiles.
// Corrupt-cache replay increases total work: retain its attained fraction.
#[allow(clippy::too_many_arguments)]
fn report_main_tile(progress:&mut dyn ProgressSink,stage:&'static str,done:u64,total:u64,
    index:u32,tiles:u32,fraction:&mut u64) {
    const SCALE:u64=1_000_000;
    let current=if tiles>0{u64::from(index.min(tiles))*SCALE/u64::from(tiles)}else{0};
    *fraction=(*fraction).max(current);
    progress.pass_fraction(stage,done,total,*fraction,SCALE);
}
// A single turn of the pipeline owns the current GPU tile, at most one
// prefetched input, and at most one older output. Threads never own a
// checkpoint, a mutable cache lease, the GPU context, or an Android callback.
struct PackedCore {
    rgb: spektrafilm_gpu::ExportRgb,
    x: u32,
    y: u32,
}

impl PackedCore {
    fn write(mut self, out: &mut ExportOutputWriter, stride: u32, exposure: f64,
             mut proof: Option<&mut crate::film_log_reuse::RowProof<'_>>,
             sampler: Option<&mut crate::scan_preview::TileSampler>,
             recycle: Option<&spektrafilm_gpu::wgpu_backend::WgpuBackend>) -> Result<u64> {
        let data = &mut self.rgb.data;
        if exposure != 1.0 {
            if data.len() >= 65_536 && rayon::current_num_threads() > 1 {
                use rayon::prelude::*;
                let all_finite = data
                    .par_chunks_mut(65_536)
                    .map(|chunk| {
                        for v in chunk.iter_mut() {
                            *v = (f64::from(*v) * exposure) as f32;
                        }
                        spektrafilm_gpu::finite_f32(chunk)
                    })
                    .reduce(|| true, |a, b| a & b);
                if !all_finite { return Err(err("NONFINITE_OUTPUT")); }
            } else {
                for v in data.iter_mut() { *v = (f64::from(*v) * exposure) as f32; }
                if !spektrafilm_gpu::finite_f32(data) { return Err(err("NONFINITE_OUTPUT")); }
            }
        }
        if let Some(s) = sampler {
            s.capture_f32(self.x, self.y, self.rgb.width, self.rgb.height, data);
        }
        #[cfg(target_endian="big")]
        for v in data.iter_mut() { *v = f32::from_bits(v.to_bits().swap_bytes()); }
        let bytes: &[u8] = bytemuck::cast_slice(data);
        let row_len = self.rgb.width as usize * 12;
        let batch = if self.rgb.width == stride { bytes.len() } else { row_len };
        let can_batch_proof = proof
            .as_ref()
            .is_some_and(|p| p.can_batch_tile(self.x, self.y, self.rgb.width, self.rgb.height, bytes.len()));
        if can_batch_proof && rayon::current_num_threads() > 1 {
            let mut write_res: Result<()> = Ok(());
            let mut digests = Vec::new();
            let tile_w = self.rgb.width;
            let base_x = self.x;
            let base_y = self.y;
            let out_ref = &mut *out;
            rayon::in_place_scope(|scope| {
                let digests_ref = &mut digests;
                scope.spawn(move |_| {
                    *digests_ref = crate::film_log_reuse::hash_tile_rows_parallel(tile_w, bytes);
                });
                for (i, line) in bytes.chunks_exact(batch).enumerate() {
                    let y = base_y + i as u32;
                    let offset = (u64::from(y) * u64::from(stride) + u64::from(base_x)) * 12;
                    if let Err(e) = out_ref.write_at(line, offset) {
                        write_res = Err(e);
                        break;
                    }
                }
            });
            write_res?;
            if let Some(p) = proof.as_mut() {
                p.commit_tile_digests(self.x, self.y, self.rgb.height, &digests);
            }
        } else {
            for (i, line) in bytes.chunks_exact(batch).enumerate() {
                let y = self.y + i as u32;
                let offset = (u64::from(y) * u64::from(stride) + u64::from(self.x)) * 12;
                out.write_at(line, offset)?;
                if let Some(proof) = proof.as_mut() {
                    for (dy, row) in line.chunks_exact(row_len).enumerate() {
                        proof.record(self.x, y + dy as u32, row);
                    }
                }
            }
        }
        if self.x + self.rgb.width == stride {
            out.retire_rows(self.y + self.rgb.height, stride);
        }
        let written = bytes.len() as u64;
        if let Some(gpu) = recycle { gpu.recycle_export_rgb(self.rgb.data); }
        Ok(written)
    }
}

const IO_STAGES: [&str; 24] = [
    "in_io_read", "in_io_tail", "in_io_sync", "in_upload_worker",
    "in_read_worker", "in_write_worker", "in_wait_read", "in_wait_upload",
    "in_wait_write", "in_wait_backup", "in_wait_join", "in_wait_final",
    "in_physical", "in_direct_write", "in_direct_gamut", "in_spatial_endpoints",
    // Nonoverlapping portions of in_physical. The paired FIR has only
    // one readback and cannot be charged separately to each axis.
    "in_physical_h", "in_physical_v", "in_physical_hv", "in_physical_accumulate",
    // Worker subintervals can overlap GPU processing. Queue capacity is a
    // subset of in_wait_write. Neither belongs in the additive tail again.
    "in_map_acquire", "in_map_fill", "in_source_io", "in_queue_capacity",
];
thread_local! {
    static IO_COUNTS: std::cell::Cell<[u64;3]> = const { std::cell::Cell::new([0;3]) };
    static TILE_IO_MS: std::cell::Cell<[f64;IO_STAGES.len()]> =
        const { std::cell::Cell::new([0.;IO_STAGES.len()]) };
}
fn ms(start: Instant, end: Instant) -> f64 {
    end.saturating_duration_since(start).as_secs_f64()*1000.
}
fn count_io(slot: usize) {
    IO_COUNTS.with(|cell| {
        let mut v = cell.get();
        v[slot] += 1;
        cell.set(v);
    });
}

fn record_input(input: &spektrafilm_gpu::ExportInput) {
    if let Some(reused) = input.mapping_reused { count_io(usize::from(reused)); }
    TILE_IO_MS.with(|cell| {
        let mut t = cell.get();
        t[20] += input.map_acquire_ms;
        t[21] += input.map_fill_ms;
        t[22] += input.source_io_ms;
        cell.set(t);
    });
}

fn record_io(slot: usize, start: Instant) {
    TILE_IO_MS.with(|c| {
        let mut v=c.get();
        let elapsed=ms(start, Instant::now());
        v[slot]+=elapsed;
        if slot==1 { v[11]+=elapsed; }
        c.set(v);
    });
}

// Worker durations overlap. Attribute only the exposed wait to the worker
// that finished last. Queue delay before that worker ran belongs to join.
#[derive(Default)]
struct TileWorkers {
    read: Option<(Instant, Instant, Instant)>,
    write: Option<(Instant, Instant)>,
    backup: Option<(Instant, Instant)>,
}
impl TileWorkers {
    fn record(self, rendered: Instant, joined: Instant) {
        TILE_IO_MS.with(|c| {
            let mut v = c.get();
            let mut last = rendered;
            let mut exposed = [0.; 4];
            if let Some((start, read, uploaded)) = self.read {
                v[4] += ms(start, read);
                if uploaded > last {
                    last = uploaded;
                    exposed[0] = ms(rendered.max(start), read);
                    exposed[1] = ms(rendered.max(read), uploaded);
                }
            }
            if let Some((start, end)) = self.write {
                v[5] += ms(start, end);
                if end > last {
                    last = end;
                    exposed = [0., 0., ms(rendered.max(start), end), 0.];
                }
            }
            if let Some((start, end)) = self.backup {
                if end > last {
                    exposed = [0., 0., 0., ms(rendered.max(start), end)];
                }
            }
            let tail = ms(rendered, joined);
            v[1] += tail;
            v[10] += (tail - exposed.iter().sum::<f64>()).max(0.);
            for (slot, value) in v[6..10].iter_mut().zip(exposed) { *slot += value; }
            c.set(v);
        });
    }
}

/// Owned independently of the next tile's input, capture and command
/// buffers. Dropping the ticket on any error drains its queue submission.
struct SubmittedCore<'a> {
    ticket: spektrafilm_gpu::ExportSubmission<'a>,
    capture: Option<spektrafilm_gpu::FilmDensityCapture>,
    rect: [u32; 4],
}
struct ResolvedCore {
    tile: PackedCore,
    capture: Option<spektrafilm_gpu::FilmDensityCapture>,
}

impl SubmittedCore<'_> {
    fn readback(mut self) -> Result<ResolvedCore> {
        let rgb = match self.capture.as_mut() {
            Some(c) => self.ticket.finish_capture(c),
            None => self.ticket.finish(),
        }.ok_or_else(|| err("GPU_EXECUTION_FAILED"))?;
        let [x, y, w, h] = self.rect;
        if (rgb.width, rgb.height) != (w, h) || rgb.data.len() != w as usize * h as usize * 3 {
            return Err(err("INVALID_OUTPUT_SHAPE"));
        }
        Ok(ResolvedCore { tile: PackedCore { rgb, x, y }, capture: self.capture })
    }
}

impl ResolvedCore {
    fn publish(self, queue: &WriteQueue, allowance: u64,
        negative: &mut Option<crate::negative_preview::GpuDensityAssembly>,
        unavailable: &mut &'static str, cancelled: &mut impl FnMut() -> bool,
    ) -> Result<()> {
        cancel(cancelled)?;
        accept_capture(self.capture, negative, unavailable);
        queue.push(self.tile, allowance, cancelled)
    }
}

fn accept_capture(capture: Option<spektrafilm_gpu::FilmDensityCapture>,
    negative: &mut Option<crate::negative_preview::GpuDensityAssembly>, unavailable: &mut &'static str,
) {
    if let Some(c) = capture {
        let accepted = negative.as_mut().is_some_and(|a| c.result.as_ref().is_some_and(|v| a.add(&c.samples, v)));
        if !accepted { *negative = None; *unavailable = "failed"; }
    }
}

enum TileResult<'a> {
    Submitted(spektrafilm_gpu::ExportSubmission<'a>),
    Packed(spektrafilm_gpu::ExportRgb),
    Ready(spektrafilm_math::image::ImageBuf),
    Linear(spektrafilm_core::pipeline::PendingGamut<'a>),
}

/// At most one linear tile can be live alongside the next submission. Use
/// only the existing donor-grain allowance on jobs that cannot use a donor.
/// Check capacity (not length), since an in-place crop can retain a larger Vec.
struct GamutTile<'a> {
    work: spektrafilm_core::pipeline::PendingGamut<'a>,
    x: u32,
    y: u32,
    right: u32,
    end: u32,
}

// During overlap both the previous capture and the current tile may be
// live. Count the duplicate sample metadata, indices and readback capacity.
fn duplicate_capture_bytes(samples: u64) -> u64 {
    if samples == 0 { 0 } else { samples.saturating_mul(80).saturating_add(256) }
}

// The writer may still own older cores when a new tile is submitted. Split
// the donor slot once per pass so neither consumer can spend the other's
// bytes. Keep room for one full RGB core even on a variable grid (None).
fn split_write_allowance(donor: u64, rgb_plane: u64, peak: Option<u64>) -> (u64, u64) {
    let room = donor.saturating_sub(rgb_plane);
    let taps = peak.map_or(room, duplicate_capture_bytes).min(room);
    (donor - taps, taps)
}

// Only spend the remainder of an already selected plan, after reserving
// fields, capture, row proofs and every other live charge. Never change the
// grid to grow the queue. Sequential phases share a peak, not a sum.
struct WriteBudget {
    cap: u64,
    peak: u64,
    passes: Vec<crate::adreno::WritePassStats>,
}

impl WriteBudget {
    fn new(mib: u32) -> Self {
        Self { cap: u64::from(mib) << 20, peak: 0, passes: Vec::new() }
    }

    fn reserve(&mut self, plan: TilePlan, base: u64, asynchronous: bool) -> u64 {
        // A packed readback may retain its expanded allocation even after
        // cropping. Charge capacity as WriteQueue::push does, and still cap
        // the top-up by the unused portion of this exact pass.
        let target = u64::from(plan.expanded_width)
            .saturating_mul(u64::from(plan.expanded_rows)).saturating_mul(24);
        let extra = if asynchronous && !plan.whole {
            target.saturating_sub(base).min(12 << 20).min(self.cap.saturating_sub(plan.estimated_bytes))
        } else { 0 };
        self.peak = self.peak.max(plan.estimated_bytes + extra);
        extra
    }
}

#[derive(Default)]
struct WriteQueueState {
    queue: std::collections::VecDeque<(PackedCore, u64)>,
    in_flight_bytes: u64,
    peak_bytes: u64,
    closed: bool,
    hashing: bool,
    aborted: bool,
    error: Option<EngineError>,
}

struct WriteQueue {
    state: std::sync::Mutex<WriteQueueState>,
    cv: std::sync::Condvar,
    completed_rows: std::sync::atomic::AtomicU32,
}

impl WriteQueue {
    fn new() -> Self {
        Self {
            state: std::sync::Mutex::new(WriteQueueState::default()),
            cv: std::sync::Condvar::new(),
            completed_rows: std::sync::atomic::AtomicU32::new(0),
        }
    }

    fn abort(&self) {
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        s.aborted = true;
        s.queue.clear();
        s.in_flight_bytes = 0;
        self.cv.notify_all();
    }

    fn push(&self, tile: PackedCore, allowance: u64, cancelled: &mut impl FnMut() -> bool) -> Result<()> {
        let tile_bytes = tile.rgb.data.capacity() as u64 * 4;
        let wait_start = Instant::now();
        let mut waited = false;
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if let Some(e) = s.error.take() {
                return Err(e);
            }
            if s.aborted {
                return Err(err("IO_ERROR"));
            }
            let fits = if tile_bytes <= allowance {
                s.in_flight_bytes.saturating_add(tile_bytes) <= allowance
            } else {
                s.in_flight_bytes == 0
            };
            if fits {
                break;
            }
            waited = true;
            let (next, wake) = self.cv.wait_timeout(s, std::time::Duration::from_millis(5))
                .unwrap_or_else(|e| e.into_inner());
            s = next;
            if wake.timed_out() {
                drop(s);
                cancel(cancelled)?;
                s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            }
        }
        if waited {
            let wait_ms = ms(wait_start, Instant::now());
            TILE_IO_MS.with(|c| {
                let mut v = c.get();
                v[1] += wait_ms;
                v[8] += wait_ms;
                v[23] += wait_ms;
                count_io(2);
                c.set(v);
            });
        }
        s.in_flight_bytes = s.in_flight_bytes.saturating_add(tile_bytes);
        s.peak_bytes = s.peak_bytes.max(s.in_flight_bytes);
        s.queue.push_back((tile, tile_bytes));
        self.cv.notify_all();
        if tile_bytes > allowance {
            let drain_start = Instant::now();
            while s.in_flight_bytes > 0 && s.error.is_none() && !s.aborted {
                let (next, wake) = self.cv.wait_timeout(s, std::time::Duration::from_millis(5))
                    .unwrap_or_else(|e| e.into_inner());
                s = next;
                if wake.timed_out() {
                    drop(s);
                    cancel(cancelled)?;
                    s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                }
            }
            let drain_ms = ms(drain_start, Instant::now());
            TILE_IO_MS.with(|c| {
                let mut v = c.get();
                v[1] += drain_ms;
                v[8] += drain_ms;
                v[23] += drain_ms;
                count_io(2);
                c.set(v);
            });
            if let Some(e) = s.error.take() {
                return Err(e);
            }
            if s.aborted {
                return Err(err("IO_ERROR"));
            }
        }
        Ok(())
    }

    /// A single consumer watches a monotonically increasing watermark.
    /// Wakeups may coalesce. Closing the queue does not freeze its last
    /// (possibly still in flight) tile or discard an outstanding digest.
    fn hash_rows(&self, stream: &mut crate::checkpoint::RollingOutput, width: u32) {
        let _guard = HashGuard(self);
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if s.aborted { return; }
            let rows = self.completed_rows.load(std::sync::atomic::Ordering::Acquire);
            let ready = u64::from(rows) * u64::from(width) * 12;
            if !stream.pending(ready) {
                if s.closed && s.in_flight_bytes == 0 { return; }
                s = self.cv.wait(s).unwrap_or_else(|e| e.into_inner());
                continue;
            }
            drop(s);
            let step = stream.step(ready, 4 * 1024 * 1024);
            s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if let Err(error) = step {
                s.error.get_or_insert_with(|| io(error));
                s.aborted = true;
                self.cv.notify_all();
                return;
            }
        }
    }

    fn finish(&self, cancelled: &mut impl FnMut() -> bool) -> Result<()> {
        let drain_start = Instant::now();
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        s.closed = true;
        self.cv.notify_all();
        while (!s.queue.is_empty() || s.in_flight_bytes > 0 || s.hashing) && s.error.is_none() && !s.aborted {
            let (next, wake) = self.cv.wait_timeout(s, std::time::Duration::from_millis(5))
                .unwrap_or_else(|e| e.into_inner());
            s = next;
            if wake.timed_out() {
                drop(s);
                cancel(cancelled)?;
                s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            }
        }
        let drain_ms = ms(drain_start, Instant::now());
        TILE_IO_MS.with(|c| {
            let mut v = c.get();
            v[1] += drain_ms;
            v[11] += drain_ms;
            c.set(v);
        });
        if let Some(e) = s.error.take() {
            return Err(e);
        }
        if s.aborted {
            return Err(err("IO_ERROR"));
        }
        Ok(())
    }
}

struct HashGuard<'a>(&'a WriteQueue);
impl Drop for HashGuard<'_> {
    fn drop(&mut self) {
        let mut state = self.0.state.lock().unwrap_or_else(|e| e.into_inner());
        state.hashing = false;
        if std::thread::panicking() {
            state.aborted = true;
            state.error.get_or_insert_with(|| err("ENGINE_PANIC"));
        }
        self.0.cv.notify_all();
    }
}

struct WriteQueueAbortGuard<'a> {
    queue: Option<&'a WriteQueue>,
}

impl Drop for WriteQueueAbortGuard<'_> {
    fn drop(&mut self) {
        if let Some(q) = self.queue {
            q.abort();
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn render_tiles(pipe:&Pipeline,gpu:&spektrafilm_gpu::wgpu_backend::WgpuBackend, writes: &mut WriteBudget,
    fields:Option<&spektrafilm_core::pipeline::DiffusionScatteredFields>,input:&Path,output:&Path,
    width:u32,height:u32,halo:u32,plan:TilePlan,edges:Option<&crate::gpu_edge::EdgePlan>,phase:TilePhase,exposure:f64,
    tile_index:&mut u32,tile_total:u32,main_fraction:&mut u64,submits_before:u64,start:Instant,
    cancelled:&mut impl FnMut()->bool,progress:&mut dyn ProgressSink,negative:&mut Option<crate::negative_preview::GpuDensityAssembly>,exact_unavailable:&mut &'static str,mut log_cache:Option<&mut crate::film_log_reuse::Lease<'_>>, deferred:Option<(&mut Option<File>, Option<&mut Checkpoints>)>, scan_sampler:Option<&mut crate::scan_preview::TileSampler>, allow_committed_output:bool)->Result<(u64,u64)> {
    let stage=if plan.whole{"gpu_full_chain"}else{"gpu_tiled_chain"};
    let expanded_pixels = edges.map_or_else(
        || tile_cost(width,height,halo,plan.width,plan.rows).expanded_pixels,
        |e| e.expanded_pixels,
    );
    let output_pass=matches!(phase, TilePhase::FromFilmLog | TilePhase::Full) && !plan.whole
        && !pipe.film.is_omitted() && !pipe.print.is_omitted() && pipe.donor_grain.is_none();
    let on_device = output_pass && pipe.can_finish_export_on_device();
    #[cfg(test)]
    let on_device = on_device && !CPU_FINISH.with(|v|v.get());
    let packed_cpu=output_pass && !on_device && pipe.can_defer_gpu_gamut();
    let overlap = !on_device && phase == TilePhase::FromFilmLog && !plan.whole
        && pipe.donor_grain.is_none() && pipe.can_defer_gpu_gamut()
        && rayon::current_thread_index().is_some() && rayon::current_num_threads() > 1;
    let allowance = u64::from(plan.expanded_width) * u64::from(plan.expanded_rows)
        * DONOR_SLOT_BYTES_PER_PIXEL;
    let spatial_endpoint = matches!(phase, TilePhase::ScatteredRaw | TilePhase::PostHalationRaw);
    let endpoint_started = spatial_endpoint.then(Instant::now);
    let produces_log = matches!(phase, TilePhase::FilmLog | TilePhase::PostHalationRaw);
    let compact_io = (phase == TilePhase::FilmLog || spatial_endpoint || on_device)
        && !pipe.params.gpu_render_mode.is_reference();
    // On f64 builds the removed widening allocation accounted for 24 bytes
    // per expanded pixel. Use 12 for the next input and 12 for its upload. Use the free
    // donor slot for previous readback(s) strictly within `allowance`, without changing the tile plan.
    // A cold lease reads ordinary input / freshly written FilmLog. The
    // prefix writer can generate its row proofs in the same scoped task.
    // On a hit, only VerifiedRows may prefetch. Corruption replay, like
    // cache publication, remains on the calling thread.
    let verified_read = phase == TilePhase::FromFilmLog
        && log_cache.as_ref().is_some_and(|cache| cache.is_hit());
    let parallel_io = compact_io && cfg!(feature="precision-f64")
        && pipe.donor_grain.is_none()
        && rayon::current_thread_index().is_some() && rayon::current_num_threads() >= 3;
    // The output slot already owns a capture allowance from peak_reservation.
    // Variable edge plans keep their own conservative allocation policy.
    let max_samples = negative.as_ref().filter(|_| output_pass && edges.is_none())
        .and_then(|a| a.peak_capture_samples(plan.width, plan.rows)).unwrap_or(0) as u64;
    #[cfg(not(feature = "resource-audit"))]
    let _tile_scope = (compact_io || packed_cpu).then(|| gpu.export_tile_scope_with_capture(
        u64::from(plan.expanded_width) * u64::from(plan.expanded_rows), max_samples));
    struct PreuploadPoolGuard<'a>(&'a spektrafilm_gpu::wgpu_backend::WgpuBackend);
    impl Drop for PreuploadPoolGuard<'_> {
        fn drop(&mut self) {
            self.0.clear_preupload_pool();
        }
    }
    let _preupload_guard = parallel_io.then(|| PreuploadPoolGuard(gpu));
    let preupload_min_bytes = u64::from(plan.expanded_width) * u64::from(plan.expanded_rows) * 12;
    let pinned = if compact_io || packed_cpu { pipe.pinned_export_pipeline(width, height) } else { None };
    let pipe = pinned.as_ref().unwrap_or(pipe);
    let session=(compact_io || packed_cpu).then(||pipe.export_session());
    let use_async_writer = parallel_io
        && !packed_cpu
        && session.is_some()
        && !cfg!(feature = "resource-audit")
        && rayon::current_num_threads() >= 4;
    let peak = if use_async_writer && !verified_read && output_pass && negative.is_some() {
        edges.is_none().then_some(max_samples)
    } else {
        Some(0)
    };
    let (base, tap_allowance) = split_write_allowance(allowance, preupload_min_bytes, peak);
    let extra_bytes = writes.reserve(plan, base, use_async_writer);
    let writer_allowance = base + extra_bytes;
    let pass_io = TILE_IO_MS.with(|c| c.get());
    let pass_stalls = IO_COUNTS.with(|c| c.get()[2]);
    let mut spare = Vec::new();
    let mut prefetched: Option<([u32;4], spektrafilm_gpu::ExportInput)> = None;
    let mut previous_core: Option<PackedCore> = None;
    let mut pending: Option<GamutTile<'_>> = None;
    let mut row = 0;
    let output_core = phase == TilePhase::FilmLog || phase == TilePhase::FromFilmLog || (phase == TilePhase::Full && !plan.whole);
    let geometry=GpuWorkProgress {
        tile_phase:Some(match phase{TilePhase::Full=>"full",TilePhase::FilmLog=>"film_log",TilePhase::FromFilmLog=>"from_film_log",TilePhase::ScatteredRaw=>"scattered_raw",TilePhase::PostHalationRaw=>"post_halation_raw"}),
        core_width:plan.width,core_height:plan.rows,expanded_width:plan.expanded_width,expanded_height:plan.expanded_rows,halo,
        expanded_ratio:expanded_pixels as f64/(u64::from(width)*u64::from(height))as f64,
        plan_bytes:plan.estimated_bytes + extra_bytes,
        reserved_bytes:(plan.estimated_bytes + extra_bytes).saturating_sub(FIXED_BYTES).saturating_sub(u64::from(plan.expanded_width)*u64::from(plan.expanded_rows)*BAND_BYTES_PER_PIXEL),
        ..GpuWorkProgress::default()
    };
    // RESOURCE_PROBE_BEGIN
    #[cfg(feature="resource-audit")]
    if let Some(fields)=fields {
        if let Some(field)=fields.camera.as_ref(){crate::resource_probe::observe_vec("retained_camera_field_f32",&field.field);}
        if let Some(field)=fields.enlarger.as_ref(){crate::resource_probe::observe_vec("retained_enlarger_field_f32",&field.field);}
    }
    // RESOURCE_PROBE_END
    let positioned = prefer_positioned(use_async_writer, width, height, plan.width);
    let writer = ExportOutputWriter::open(output, width, height, parallel_io, positioned)?;
    let mapped = writer.is_mapped();
    let mut out_slot = Some(writer);
    // Ownership starts only after create_new succeeds; never remove a foreign collision.
    let mut owned=OutputGuard{path:output.to_owned(),keep:false};
    // Spread checkpoint work over the next band rather than hashing
    // 16 MiB in a burst. Leave 25% headroom to catch up at clipped edges.
    let quota = (u64::from(plan.width) * u64::from(plan.rows) * 15).max(2*1024*1024);
    let mut written=0u64;let mut bytes_read=0u64;let mut y=0u32;
    // A two-worker export cannot run the three-way upload pipeline.
    // Its packed on-device result is written synchronously, however, so
    // the last column already freezes every row above it. The otherwise
    // idle CPU can digest those rows while the next band is on the GPU.
    let digest_only = on_device && compact_io && !parallel_io
        && cfg!(all(feature="precision-f64", not(feature="resource-audit")))
        && rayon::current_thread_index().is_some() && rayon::current_num_threads() == 2;
    let mut rolling=if (parallel_io || digest_only) && output_pass {
        deferred.as_ref().and_then(|(_,cp)|cp.as_deref()?.prepare_output(output, allow_committed_output))
    }else{None};
    let mut complete_rows=0u32;

    let source_reader = if !verified_read {
        cancel(cancelled)?;
        Some(ExportSourceReader::open(input, width, height)?)
    } else {
        None
    };

    let (writer_proof, mut main_log_cache) = if use_async_writer && produces_log {
        (log_cache.as_deref_mut().and_then(|c| c.row_proof()), None)
    } else {
        (None, log_cache)
    };
    let (mut main_sampler, writer_sampler) = if use_async_writer {
        (None, scan_sampler)
    } else {
        (scan_sampler, None)
    };
    let async_queue = use_async_writer.then(WriteQueue::new);
    let mut async_out_return: Option<ExportOutputWriter> = None;
    let mut async_written = 0u64;
    let mut async_worker_ms = 0.0f64;

    // Neither condvar can park an export pool worker. A parked Rayon
    // task can otherwise run in a nested join on the producer itself.
    let digest_queue = (digest_only && rolling.is_some()).then(WriteQueue::new);
    let work_queue = async_queue.as_ref().or(digest_queue.as_ref());
    let mut background = work_queue.and_then(|_| rolling.take());
    let loop_res: Result<()> = std::thread::scope(|writer_scope| {
        let mut abort_guard = WriteQueueAbortGuard { queue: work_queue };
        if let (Some(q), Some(stream)) = (work_queue, background.as_mut()) {
            q.state.lock().unwrap_or_else(|e| e.into_inner()).hashing = true;
            std::thread::Builder::new().name("film-checkpoint".into()).stack_size(512 * 1024)
                .spawn_scoped(writer_scope, move || q.hash_rows(stream, width)).map_err(io)?;
        }
        if let Some(q) = async_queue.as_ref() {
            let mut w_out = out_slot.take().unwrap();
            let mut w_proof = writer_proof;
            let mut w_sampler = writer_sampler;
            let out_dest = &mut async_out_return;
            let written_dest = &mut async_written;
            let ms_dest = &mut async_worker_ms;
            std::thread::Builder::new().name("film-spool".into()).stack_size(512 * 1024)
                .spawn_scoped(writer_scope, move || {
                use std::sync::atomic::Ordering;
                struct WriterGuard<'a> {
                    q: &'a WriteQueue,
                    normal_exit: bool,
                }
                impl Drop for WriterGuard<'_> {
                    fn drop(&mut self) {
                        if !self.normal_exit {
                            let mut s = self.q.state.lock().unwrap_or_else(|e| e.into_inner());
                            s.aborted = true;
                            s.error.get_or_insert_with(|| err("ENGINE_PANIC"));
                            s.queue.clear();
                            s.in_flight_bytes = 0;
                            self.q.cv.notify_all();
                        }
                    }
                }
                let mut writer_guard = WriterGuard { q, normal_exit: false };
                let mut total_written = 0u64;
                let mut total_ms = 0.0f64;
                loop {
                    let item = {
                        let mut s = q.state.lock().unwrap_or_else(|e| e.into_inner());
                        loop {
                            if s.aborted {
                                s.queue.clear();
                                s.in_flight_bytes = 0;
                                q.cv.notify_all();
                                break None;
                            }
                            if let Some(item) = s.queue.pop_front() {
                                break Some(item);
                            }
                            if s.closed {
                                break None;
                            }
                            s = q.cv.wait(s).unwrap_or_else(|e| e.into_inner());
                        }
                    };
                    let Some((tile, tile_bytes)) = item else { break; };
                    let completed_y = (tile.x + tile.rgb.width == width)
                        .then_some(tile.y + tile.rgb.height);
                    let at = Instant::now();
                    let res = crate::export_execution::run_writer_cpu(||
                        tile.write(&mut w_out, width, exposure, w_proof.as_mut(), w_sampler.as_deref_mut(), Some(gpu)));
                    total_ms += ms(at, Instant::now());
                    match res {
                        Ok(n) => {
                            total_written += n;
                            if let Some(row_done) = completed_y {
                                q.completed_rows.store(row_done, Ordering::Release);
                            }
                            let mut s = q.state.lock().unwrap_or_else(|e| e.into_inner());
                            s.in_flight_bytes = s.in_flight_bytes.saturating_sub(tile_bytes);
                            q.cv.notify_all();
                        }
                        Err(e) => {
                            let mut s = q.state.lock().unwrap_or_else(|e| e.into_inner());
                            s.error = Some(e);
                            s.aborted = true;
                            s.queue.clear();
                            s.in_flight_bytes = 0;
                            q.cv.notify_all();
                            break;
                        }
                    }
                }
                *written_dest = total_written;
                *ms_dest = total_ms;
                *out_dest = Some(w_out);
                writer_guard.normal_exit = true;
            }).map_err(io)?;
        }

        let upload = parallel_io.then_some((gpu, preupload_min_bytes));
        let mut submitted: Option<SubmittedCore<'_>> = None;
        while y<height {
            let step_y = edges.map_or(plan.rows, |e| e.ys[row]);
            row += 1;
            let mut column = 0;
            let end=y.saturating_add(step_y).min(height);
            let top=y.saturating_sub(halo);let bottom=end.saturating_add(halo).min(height);
            if let Some(reader) = source_reader.as_ref() {
                reader.advise_row_band(top, bottom.saturating_add(step_y).min(height));
            }
            let mut x=0;
            while x<width {
                cancel(cancelled)?;
                let step_x = edges.map_or(plan.width, |e| e.xs[column]);
                column += 1;
                let right=x.saturating_add(step_x).min(width);
                let left=x.saturating_sub(halo);let outer_right=right.saturating_add(halo).min(width);
                let (ew,eh)=(outer_right-left,bottom-top);
                if ew>plan.expanded_width||eh>plan.expanded_rows{return Err(err("GPU_MEMORY_BUDGET"));}
                *tile_index+=1;
                progress.gpu_event(GpuWorkProgress{tile_index:*tile_index,tile_total,completed_submits:gpu.thread_submits().saturating_sub(submits_before),..geometry});
                let read_start=Instant::now();
                let values=if let Some((rect,values))=prefetched.take() {
                    if rect != [left,top,ew,eh] { return Err(err("INVALID_OUTPUT_SHAPE")); }
                    // Authenticated reader bytes are accounted for by the lease.
                    if !verified_read { bytes_read+=values.len() as u64*4; }
                    TILE_IO_MS.with(|c|{let mut t=c.get();t[3]+=values.upload_ms;c.set(t);});
                    values
                } else if verified_read {
                    let mut input = main_log_cache.as_deref_mut().ok_or_else(||err("FILMLOG_CACHE_CORRUPT"))?
                        .verified_rows().and_then(|r| r.read([left,top,ew,eh], Vec::new(), cancelled))
                        .map_err(cache_read_error)?;
                    input.source_io_ms = ms(read_start, Instant::now());
                    input
                } else {
                    let (values, _) = source_reader
                        .as_ref()
                        .ok_or_else(|| err("IO_ERROR"))?
                        .prepare([left,top,ew,eh], Vec::new(), upload)?;
                    bytes_read += values.len() as u64*4;
                    values
                };
                record_io(0, read_start);
                record_input(&values);
                cancel(cancelled)?;
                #[cfg(test)]
                if std::env::var("FILMROOM_LARGE_GPU_SMOKE").as_deref()==Ok("1"){eprintln!("GPU_TILE_BEGIN x={x} y={y} core={}x{} expanded={ew}x{eh} completedSubmits={} elapsedSeconds={}",right-x,end-y,gpu.thread_submits(),start.elapsed().as_secs_f64());}
                let tile_submits=gpu.thread_submits();let mut reported_batch=0;
                let mut checkpoint=||{
                    if gpu.thread_submits()>tile_submits {if let Some(batch)=gpu.thread_resident_progress(){
                        if batch.completed_batches>reported_batch {reported_batch=batch.completed_batches;
                            progress.gpu_event(GpuWorkProgress{phase:Some(batch.stage.as_str()),tile_index:*tile_index,tile_total,batch_index:batch.completed_batches,batch_elapsed_ms:batch.batch_elapsed_ms,chain_wait_ms:batch.chain_gpu_wait_ms,completed_submits:gpu.thread_submits().saturating_sub(submits_before),..geometry});
                        }
                    }}
                    !cancelled()
                };
                let tile=spektrafilm_core::pipeline::TileContext{full_width:width,full_height:height,x:left,y:top};
                let core = TileCore { x: x - left, y: y - top, width: right - x, height: end - y };
                let request=negative.as_ref().filter(|_|phase!=TilePhase::FilmLog).map(|a|a.samples_for_core(left,top,x,y,right,end)).unwrap_or_default();
                let mut capture=(!request.is_empty()).then(||spektrafilm_gpu::FilmDensityCapture{samples:request,result:None});
                // Two 12 B/pixel input Vecs fund an in-flight primary and
                // one readback. Defer only if duplicate taps also fit their
                // share of the donor slot, including unused Vec capacity.
                let samples = capture.as_ref().map_or(0, |tap| tap.samples.capacity() as u64);
                let defer = use_async_writer && !verified_read && values.cpu_data().is_none()
                    && duplicate_capture_bytes(samples.max(max_samples)) <= tap_allowance;
                let mut render = || {
                    if let Some(session)=session.as_ref() {
                        use spektrafilm_gpu::{ChainStart,ChainStop};
                        let start = match phase {
                            TilePhase::FromFilmLog => ChainStart::FilmLog,
                            TilePhase::PostHalationRaw => ChainStart::PostHalationRaw,
                            _ => ChainStart::Rgb,
                        };
                        if packed_cpu {
                            return session.pending(&values,ew,eh,tile,core,gpu,fields,start,capture.as_mut(),
                                &mut checkpoint).map(TileResult::Linear);
                        }
                        let stop=if phase==TilePhase::ScatteredRaw {ChainStop::ScatteredRaw}
                            else if produces_log {ChainStop::FilmLog} else {ChainStop::Full};
                        if defer {
                            return session.render_pending(&values, ew, eh, tile, core, gpu, fields, start, stop,
                                capture.as_ref(), &mut checkpoint).map(TileResult::Submitted);
                        }
                        return session.render(&values,ew,eh,tile,core,gpu,fields,start,stop,capture.as_mut(),
                            &mut checkpoint).map(TileResult::Packed);
                    }
                    if overlap {
                        return pipe.begin_gpu_film_log_output(
                            &values, ew, eh, tile, core, gpu, fields, capture.as_mut(), &mut checkpoint,
                        ).map(TileResult::Linear);
                    }
                    match (phase,capture.as_mut()) {
                        (TilePhase::ScatteredRaw,_)=>pipe.process_gpu_spatial_endpoint_controlled(&values,ew,eh,tile,gpu,fields,false,&mut checkpoint),
                        (TilePhase::PostHalationRaw,_)=>pipe.process_gpu_spatial_endpoint_controlled(&values,ew,eh,tile,gpu,fields,true,&mut checkpoint),
                        (TilePhase::FilmLog,_)=>pipe.tap_export_log_core(&values,ew,eh,tile,core,gpu,fields,&mut checkpoint),
                        (TilePhase::FromFilmLog, c) if on_device => pipe.finish_export_tile_on_device(
                            &values, ew, eh, tile, core, gpu, fields, c, &mut checkpoint),
                        (TilePhase::FromFilmLog, c) => pipe.process_gpu_export_tile_core_f32_controlled(
                            &values, ew, eh, tile, core, gpu, fields,
                            spektrafilm_gpu::ChainStart::FilmLog, c, &mut checkpoint),
                        (TilePhase::Full, c) if !plan.whole => pipe.process_gpu_export_tile_core_f32_controlled(
                            &values, ew, eh, tile, core, gpu, fields,
                            spektrafilm_gpu::ChainStart::Rgb, c, &mut checkpoint),
                        (TilePhase::Full, Some(c)) => pipe.process_gpu_resident_cpu_gamut_f32_capture_controlled(
                            &values, width, height, gpu, c, &mut checkpoint),
                        (TilePhase::Full, None) => pipe.process_gpu_resident_cpu_gamut_f32_controlled(
                            &values, width, height, gpu, &mut checkpoint),
                    }.map(TileResult::Ready)
                };
                let mut ready_previous = None;
                let rendered = if parallel_io {
                    // Use the actual grid, including balanced edges and clipped halos.
                    let next = if right == width && end == height { None } else {
                        let (nx,ny,col,ri) = if right == width { (0,end,0,row) }
                            else { (right,y,column,row-1) };
                        let step_x = edges.map_or(plan.width, |e| e.xs[col]);
                        let step_y = edges.map_or(plan.rows, |e| e.ys[ri]);
                        let l=nx.saturating_sub(halo);
                        let t=ny.saturating_sub(halo);
                        let w=nx.saturating_add(step_x).saturating_add(halo).min(width)-l;
                        let h=ny.saturating_add(step_y).saturating_add(halo).min(height)-t;
                        if w>plan.expanded_width || h>plan.expanded_rows {
                            return Err(err("GPU_MEMORY_BUDGET"));
                        }
                        Some([l,t,w,h])
                    };
                    let mut read = Ok(None);
                    let mut write = Ok(0);
                    let prev = previous_core.take();
                    let completed=prev.as_ref().filter(|p|p.x+p.rgb.width==width)
                        .map(|p|p.y+p.rgb.height);
                    let mut progress_io=Ok(());
                    let (mut proof, reader) = if !use_async_writer && produces_log {
                        (main_log_cache.as_deref_mut().and_then(|c| c.row_proof()), None)
                    } else if verified_read && next.is_some() {
                        let cache = main_log_cache.as_deref_mut().ok_or_else(||err("FILMLOG_CACHE_CORRUPT"))?;
                        (None, Some(cache.verified_rows().map_err(cache_read_error)?))
                    } else { (None, None) };
                    let src_reader = source_reader.as_ref();
                    let mut workers = TileWorkers::default();
                    let live_complete_rows = if let Some(q) = async_queue.as_ref() {
                        q.completed_rows.load(std::sync::atomic::Ordering::Acquire)
                    } else {
                        complete_rows
                    };
                    let (current, done) = rayon::in_place_scope(|scope| {
                        if let Some(rect) = next {
                            let dest = &mut read;
                            let timing = &mut workers.read;
                            let storage = std::mem::take(&mut spare);
                            scope.spawn(move |_| {
                                let at = Instant::now();
                                let data = match reader {
                                    Some(rows) => rows.read(rect, storage, &mut || false)
                                        .map_err(cache_read_error).map(|input| (input, Instant::now())),
                                    None => match src_reader {
                                        Some(sr) => sr.prepare(rect, storage, upload),
                                        None => read_tile(input, width, height, rect, storage)
                                            .map(|input| (input, Instant::now())),
                                    },
                                };
                                let fetched = data.as_ref().map_or_else(|_| Instant::now(), |(_, t)| *t);
                                *dest = data.map(|(mut data, _)| {
                                    if verified_read || src_reader.is_none() {
                                        data.source_io_ms = ms(at, fetched);
                                    }
                                    let next = if verified_read && data.capacity() as u64 <= 3*u64::from(plan.expanded_width)*u64::from(plan.expanded_rows) {
                                        gpu.preupload_export_sized(data, preupload_min_bytes)
                                    } else { data };
                                    Some((rect,next))
                                });
                                *timing = Some((at, fetched, Instant::now()));
                            });
                        }
                        // The parallel writer may still be filling the following row.
                        let ready = u64::from(live_complete_rows)*u64::from(width)*12;
                        if let Some(stream) = rolling.as_mut().filter(|s| s.pending(ready)) {
                            let dest = &mut progress_io;
                            let timing = &mut workers.backup;
                            scope.spawn(move |_| {
                                let at = Instant::now();
                                *dest = stream.step(ready, quota).map_err(io);
                                *timing = Some((at, Instant::now()));
                            });
                        }
                        if let Some(tile) = prev {
                            let dest = &mut write;
                            let timing = &mut workers.write;
                            let writer = out_slot.as_mut().unwrap();
                            let sampler = main_sampler.as_deref_mut();
                            scope.spawn(move |_| {
                                let at = Instant::now();
                                *dest = tile.write(writer, width, exposure, proof.as_mut(), sampler, Some(gpu));
                                *timing = Some((at, Instant::now()));
                            });
                        }
                        let current = render();
                        // Keep both tickets on the encoder thread. N-1 can be
                        // mapped while the worker is still filling N+1. Wait
                        // for all worker results before publishing either tile.
                        if current.is_some() {
                            ready_previous = submitted.take().map(SubmittedCore::readback);
                        }
                        (current, Instant::now())
                    });
                    workers.record(done, Instant::now());
                    cancel(cancelled)?;
                    written += write?;
                    progress_io?;
                    if let Some(n)=completed {complete_rows=n;}
                    prefetched = read?;
                    current
                } else if let Some(previous) = pending.take() {
                    let mut finished = None;
                    let current = rayon::in_place_scope(|scope| {
                        scope.spawn(|_| {
                            let at = Instant::now();
                            finished = Some((previous.work.finish(), at.elapsed()));
                        });
                        render()
                    });
                    cancel(cancelled)?;
                    let (result, duration) = finished.ok_or_else(|| err("NONFINITE_OUTPUT"))?;
                    // Collect the worker duration on the calling thread. It
                    // overlaps the GPU, so keep it out of in_io_tail.
                    TILE_IO_MS.with(|c| {
                        let mut t=c.get(); t[14]+=duration.as_secs_f64()*1000.; c.set(t);
                    });
                    let rgb = result.ok_or_else(|| err("NONFINITE_OUTPUT"))?;
                    let at = Instant::now();
                    written += write_core(out_slot.as_mut().unwrap(), &rgb, width, previous.x, previous.y,
                        previous.x, previous.y, previous.right, previous.end, exposure, cancelled, None, main_sampler.as_deref_mut())?;
                    record_io(13, at);
                    current
                } else {
                    render()
                };
                if parallel_io && prefetched.is_some() { spare = values.into_pixels(); }
                else { drop(values); }
                cancel(cancelled)?;
                let rendered = rendered.ok_or_else(|| err(if fields.is_some_and(|f| f.has_disk_backing()) {
                    "IO_ERROR"
                } else {
                    "GPU_EXECUTION_FAILED"
                }))?;
                // The next launch is already on the queue. Complete the
                // predecessor before publishing any part of this tile, even
                // when switching to a synchronous edge or capture fallback.
                if let Some(previous) = ready_previous {
                    previous?.publish(async_queue.as_ref().unwrap(), writer_allowance,
                        negative, exact_unavailable, cancelled)?;
                }
                if !matches!(rendered, TileResult::Submitted(_)) {
                    accept_capture(capture.take(), negative, exact_unavailable);
                }
                let ready = match rendered {
                    TileResult::Submitted(ticket) => {
                        submitted = Some(SubmittedCore {
                            ticket, capture, rect: [x, y, core.width, core.height],
                        });
                        if right == width && end == height {
                            submitted.take().unwrap().readback()?.publish(async_queue.as_ref().unwrap(), writer_allowance,
                                negative, exact_unavailable, cancelled)?;
                        }
                        None
                    }
                    TileResult::Packed(rgb) => {
                        let tile = PackedCore { rgb, x, y };
                        if let Some(q) = async_queue.as_ref() {
                            q.push(tile, writer_allowance, cancelled)?;
                        } else {
                            let fits = tile.rgb.data.capacity() as u64 * 4 <= allowance;
                            if parallel_io && fits && (right < width || end < height) {
                                previous_core=Some(tile);
                            } else {
                                let at = Instant::now();
                                let mut proof=if produces_log {main_log_cache.as_deref_mut().and_then(|c|c.row_proof())} else {None};
                                written+=tile.write(out_slot.as_mut().unwrap(), width, exposure, proof.as_mut(), main_sampler.as_deref_mut(), parallel_io.then_some(gpu))?;
                                if right==width {complete_rows=end;}
                                record_io(1, at);
                            }
                        }
                        None
                    }
                    TileResult::Linear(work) if overlap && work.storage_bytes() <= allowance && (right < width || end < height) => {
                        pending = Some(GamutTile { work, x, y, right, end });
                        None
                    }
                    TileResult::Linear(work) => {
                        let at = Instant::now();
                        let rgb = work.finish().ok_or_else(|| err("NONFINITE_OUTPUT"))?;
                        record_io(14, at);
                        Some(rgb)
                    },
                    TileResult::Ready(rgb) => Some(rgb),
                };
                if let Some(rendered) = ready {
                    let (out_x, out_y, out_w, out_h) = if output_core {
                        (x, y, core.width, core.height)
                    } else {
                        (left, top, ew, eh)
                    };
                    if rendered.width!=out_w||rendered.height!=out_h||rendered.data.len()!=out_w as usize*out_h as usize*3{return Err(err("INVALID_OUTPUT_SHAPE"));}
                    if rendered.data.iter().any(|v|!v.is_finite()){return Err(err("NONFINITE_OUTPUT"));}
                    #[cfg(test)]
                    if std::env::var("FILMROOM_LARGE_GPU_SMOKE").as_deref()==Ok("1"){eprintln!("GPU_TILE_COMPLETE x={x} y={y} completedSubmits={} elapsedSeconds={}",gpu.thread_submits(),start.elapsed().as_secs_f64());}
                    let write_started=Instant::now();
                    written+=write_core(out_slot.as_mut().unwrap(),&rendered,width,out_x,out_y,x,y,right,end,exposure,cancelled,if produces_log{main_log_cache.as_deref_mut()}else{None},main_sampler.as_deref_mut())?;
                    if phase==TilePhase::FromFilmLog {record_io(13,write_started);}
                }
                let delayed = submitted.is_some();
                let columns = if delayed { x } else { right };
                report_main_tile(progress,stage,y as u64*width as u64+(end-y)as u64*columns as u64,
                    height as u64*width as u64,*tile_index - u32::from(delayed),tile_total,main_fraction);
                x=right;
            }
            if let Some(q) = &digest_queue {
                // Never announce unwritten rows, even if the tile execution
                // policy changes. Hold the predicate lock across notification.
                if written != u64::from(end) * u64::from(width) * 12 {
                    return Err(err("INVALID_OUTPUT_SHAPE"));
                }
                let mut state = q.state.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(error) = state.error.take() { return Err(error); }
                q.completed_rows.store(end, std::sync::atomic::Ordering::Release);
                q.cv.notify_all();
            }
            y=end;
        }
        if let Some(q) = work_queue {
            q.finish(cancelled)?;
            abort_guard.queue = None;
        }
        Ok(())
    });
    if use_async_writer {
        TILE_IO_MS.with(|c| {
            let mut v = c.get();
            v[5] += async_worker_ms;
            c.set(v);
        });
        written += async_written;
        if let Some(w_out) = async_out_return {
            out_slot = Some(w_out);
        }
    }
    loop_res?;
    if work_queue.is_some() { rolling = background; }
    if previous_core.is_some() || prefetched.is_some() || written != u64::from(width)*u64::from(height)*12 {
        return Err(err("INVALID_OUTPUT_SHAPE"));
    }
    let at=Instant::now();
    let out = out_slot.take().ok_or_else(|| err("IO_ERROR"))?.into_file()?;
    if let Some((writer,checkpoint)) = deferred {
        if let Some(cp)=checkpoint {cp.rolling=rolling;}
        // Transfer the original descriptor for an ordered durability barrier.
        // All scoped writes are complete. No further mutation is permitted.
        *writer=Some(out);
    } else {
        // Process-local intermediates (ScatteredRaw, FilmLog, PostHalationRaw) are
        // either unlinked immediately or discarded on restart; only final durable
        // output files require an fsync barrier.
        if !matches!(phase, TilePhase::ScatteredRaw | TilePhase::FilmLog | TilePhase::PostHalationRaw) {
            out.sync_all().map_err(io)?;
        }
        drop(out);
    }
    cancel(cancelled)?;
    record_io(2, at);
    if let Some(t) = endpoint_started {record_io(15, t);}
    if fs::metadata(output).map_err(io)?.len()!=width as u64*height as u64*12{return Err(err("INVALID_OUTPUT_SHAPE"));}
    let io_after = TILE_IO_MS.with(|c| c.get());
    let peak_bytes = async_queue.as_ref().map_or(0, |q|
        q.state.lock().unwrap_or_else(|e| e.into_inner()).peak_bytes);
    writes.passes.push(crate::adreno::WritePassStats {
        phase: geometry.tile_phase.unwrap_or("unknown"), mapped,
        plan_bytes: plan.estimated_bytes + extra_bytes,
        writer_bytes: if use_async_writer { writer_allowance } else { 0 },
        extra_bytes, peak_bytes,
        stalls: IO_COUNTS.with(|c| c.get()[2]).saturating_sub(pass_stalls),
        queue_wait_ms: io_after[23] - pass_io[23],
        upload_wait_ms: io_after[7] - pass_io[7],
        write_worker_ms: io_after[5] - pass_io[5],
        drain_ms: io_after[11] - pass_io[11],
    });
    owned.keep=true;
    Ok((bytes_read,written))
}

fn spatial_bands_plan(pipe: &Pipeline, width: u32, height: u32, plan: TilePlan) -> Option<crate::gpu_spatial::bands::Bands> {
    let (components, _, _) = pipe.gpu_physical_components(width, height)?;
    let pixels = u64::from(plan.expanded_width) * u64::from(plan.expanded_rows);
    let multiscale = !pipe.params.gpu_render_mode.is_reference();
    crate::gpu_spatial::bands::Bands::plan(width, height, &components, pixels, multiscale)
}

fn spatial_tiles(pipe: &Pipeline, width: u32, height: u32, plan: TilePlan) -> Result<u32> {
    use crate::gpu_spatial::{Axis, PhysicalBlurPlan, directional_pixel_cap};
    let (components, _, _) = pipe.gpu_physical_components(width, height).ok_or_else(|| err("INVALID_PARAMETERS"))?;
    let pixels = u64::from(plan.expanded_width) * u64::from(plan.expanded_rows);
    let multiscale = !pipe.params.gpu_render_mode.is_reference();
    if let Some(bands) = crate::gpu_spatial::bands::Bands::plan(width, height, &components, pixels, multiscale) {
        return Ok(bands.calls);
    }
    let mut total = 0u64;
    for component in components {
        for sigma in component.sigma_px {
            let blur = PhysicalBlurPlan::new(width, height, sigma, multiscale).ok_or_else(|| err("INVALID_PARAMETERS"))?;
            for axis in [Axis::Horizontal, Axis::Vertical] {
                let tile = crate::gpu_spatial::plan(blur.width, blur.height, blur.radius, axis,
                    directional_pixel_cap(blur.radius, pixels)).map_err(io)?;
                total = total.checked_add(tile.tiles).ok_or_else(|| err("INVALID_PARAMETERS"))?;
            }
        }
    }
    u32::try_from(total).map_err(|_| err("INVALID_PARAMETERS"))
}

#[allow(clippy::too_many_arguments)]
fn render_prefix(pipe:&Pipeline,gpu:&spektrafilm_gpu::wgpu_backend::WgpuBackend, writes: &mut WriteBudget,
 fields:Option<&spektrafilm_core::pipeline::DiffusionScatteredFields>,input:&Path,output:&Path,
 width:u32,height:u32,halo:u32,plan:TilePlan,prefix_edges:Option<&crate::gpu_edge::EdgePlan>,spatial:bool,index:&mut u32,total:u32,fraction:&mut u64,
 submits:u64,start:Instant,cancelled:&mut impl FnMut()->bool,progress:&mut dyn ProgressSink,
 cache:Option<&mut crate::film_log_reuse::Lease<'_>>, deferred:Option<&mut Option<File>>)->Result<(u64,u64,u64)> {
 if !spatial{return render_tiles(pipe,gpu,writes,fields,input,output,width,height,halo,plan,prefix_edges,TilePhase::FilmLog,1.,index,total,fraction,submits,start,cancelled,progress,&mut None,&mut "not_applicable",cache,deferred.map(|writer|(writer,None)),None,false).map(|(r,w)|(r,w,w));}
 let (components,scale,renormalize)=pipe.gpu_physical_components(width,height).ok_or_else(||err("INVALID_PARAMETERS"))?;
 let max_pixels=u64::from(plan.expanded_width)*u64::from(plan.expanded_rows);
 let multiscale = !pipe.params.gpu_render_mode.is_reference();
 let bands = crate::gpu_spatial::bands::Bands::plan(width, height, &components, max_pixels, multiscale);
 // Streaming bands emit logarithmic FilmLog directly (only scattered + log_path = 24 B/px).
 // Reference/audit spool fallback still stages linear physical + four scalar planes (52 B/px).
 let scratch=u64::from(width)*u64::from(height)*if bands.is_some(){24}else{52};
 // A free-space preflight is advisory; every subsequent IO error still aborts.
 #[cfg(unix)] {
  use std::os::unix::ffi::OsStrExt;
  let parent=output.parent().ok_or_else(||err("IO_ERROR"))?;
  let path=std::ffi::CString::new(parent.as_os_str().as_bytes()).map_err(|_|err("IO_ERROR"))?;
  let mut stat=std::mem::MaybeUninit::<libc::statvfs>::uninit();
  if unsafe{libc::statvfs(path.as_ptr(),stat.as_mut_ptr())}!=0{return Err(io(std::io::Error::last_os_error()));}
  let stat=unsafe{stat.assume_init()};
  let available=(stat.f_bavail as u64).saturating_mul(stat.f_frsize as u64);
  if available<scratch+64*1024*1024{return Err(err("INSUFFICIENT_STORAGE"));}
 }
 let scattered=film_log_attempt_path(output);
 let mut scatter_plan=plan;
 if let Some(grid)=prefix_edges {
     scatter_plan.expanded_width=grid.max_width;
     scatter_plan.expanded_rows=grid.max_height;
     scatter_plan.width=*grid.xs.iter().max().ok_or_else(||err("INVALID_OUTPUT_SHAPE"))?;
     scatter_plan.rows=*grid.ys.iter().max().ok_or_else(||err("INVALID_OUTPUT_SHAPE"))?;
 }
 let (r1,w1)=render_tiles(pipe,gpu,writes,fields,input,&scattered,width,height,halo,scatter_plan,prefix_edges,TilePhase::ScatteredRaw,1.,index,total,fraction,submits,start,cancelled,progress,&mut None,&mut "not_applicable",None,None,None,false)?;
 let _scattered=OutputGuard{path:scattered.clone(),keep:false};
 // The RGB chain's conservative 272 B/expanded pixel covers scalar backend
 // 48 B/px, caller's 8 B/px, row/chunk scratch and live kernels/fields.
 use crate::gpu_spatial::{Axis, PhysicalBlurPlan, directional_pixel_cap};
 let at = Instant::now();
 if let Some(bands) = bands {
     debug_assert!(bands.peak_bytes <= max_pixels*BAND_BYTES_PER_PIXEL);
     let cancellation=std::cell::RefCell::new(&mut *cancelled);
     #[cfg(not(feature="resource-audit"))]
     let _physical_pool = gpu.export_physical_scope();
     let proof = cache.and_then(|c| c.row_proof());
     let (spatial_metrics, dst) = bands.render_film_log(&scattered,output,scale,renormalize,proof,Some(gpu),
         &mut || (*cancellation.borrow_mut())(), &mut |v, job, batched| {
             let horizontal = job.axis == Axis::Horizontal;
             let (phase,slot)=if job.pair.is_some() {("physical_halation_hv",18)}
                 else if horizontal {("physical_halation_h",16)}
                 else {("physical_halation_v",17)};
             let (w,h) = (job.width,job.height);
             let (cw,ch) = if horizontal {(job.kept,h)} else {(w,job.kept)};
             *index += 1;
             progress.gpu_event(GpuWorkProgress {
                 tile_phase:Some(phase),
                 tile_index:*index,tile_total:total,core_width:cw,core_height:ch,
                 expanded_width:w,expanded_height:h,halo:job.radius,
                 expanded_ratio:f64::from(w)*f64::from(h)/(f64::from(cw)*f64::from(ch)),
                 plan_bytes:plan.estimated_bytes,reserved_bytes:plan.estimated_bytes
                     .saturating_sub(FIXED_BYTES).saturating_sub(max_pixels*BAND_BYTES_PER_PIXEL),
                 completed_submits:gpu.thread_submits().saturating_sub(submits),
                 ..GpuWorkProgress::default()
             });
             let dispatch=Instant::now();
             let out=if let Some(values) = batched { values } else {
                 gpu.export_physical_blur_axis(v,w,h,job.sigma,horizontal,
                 [job.start,job.kept],job.pair,max_pixels*64+1024*1024,
                 &mut|| !(*cancellation.borrow_mut())(), (job.component,job.channel))
                 .ok_or_else(||std::io::Error::new(if (*cancellation.borrow_mut())() {
                     std::io::ErrorKind::Interrupted
                 }else{std::io::ErrorKind::Other},"GPU physical strip failed"))?
             };
             record_io(slot,dispatch);
             report_main_tile(progress,"gpu_tiled_chain",u64::from(*index),u64::from(total),*index,total,fraction);
             Ok(out)
         }).map_err(io)?;
     record_io(12, at);
     TILE_IO_MS.with(|cell| {
         let mut io=cell.get();
         io[18]+=spatial_metrics.batched.as_secs_f64()*1000.;
         io[19]+=spatial_metrics.accumulation.as_secs_f64()*1000.;
         cell.set(io);
     });
     drop(_scattered);
     let mut owned_output = OutputGuard { path: output.to_owned(), keep: false };
     let sync_at = Instant::now();
     if let Some(writer) = deferred {
         *writer = Some(dst);
     } else {
         // Process-local FilmLog spool: flushed to OS page cache; fsync not needed.
         drop(dst);
     }
     owned_output.keep = true;
     record_io(2, sync_at);
     return Ok((r1+spatial_metrics.bytes_read,w1+spatial_metrics.bytes_written,scratch));
 }
 let physical=film_log_attempt_path(output);
 let mut directional_plans = std::collections::BTreeMap::new();
 for (component, params) in components.iter().enumerate() {
     for (channel, &sigma) in params.sigma_px.iter().enumerate() {
         let blur = PhysicalBlurPlan::new(width, height, sigma, multiscale).ok_or_else(|| err("INVALID_PARAMETERS"))?;
         for axis in [Axis::Horizontal, Axis::Vertical] {
             let tile = crate::gpu_spatial::plan(blur.width, blur.height, blur.radius, axis,
                 directional_pixel_cap(blur.radius, max_pixels)).map_err(io)?;
             directional_plans.insert((component as u32, channel as u32, axis == Axis::Horizontal), (tile, blur.radius));
         }
     }
 }
 let cancellation=std::cell::RefCell::new(&mut *cancelled);
 let spatial_metrics=crate::gpu_spatial::physical(&scattered,&physical,width,height,&components,scale,renormalize,max_pixels,multiscale,
  &mut||(*cancellation.borrow_mut())(),&mut|v,w,h,sigma,axis,component,channel|{
   *index+=1;
   let stage=if axis==Axis::Horizontal{"physical_halation_h"}else{"physical_halation_v"};
   let &(directional, radius) = directional_plans.get(&(component, channel, axis == Axis::Horizontal))
       .ok_or_else(||std::io::Error::new(std::io::ErrorKind::Other,"Missing directional plan"))?;
   progress.gpu_event(GpuWorkProgress{tile_phase:Some(stage),tile_index:*index,tile_total:total,core_width:directional.core_width,core_height:directional.core_height,expanded_width:w,expanded_height:h,halo:radius,expanded_ratio:directional.expanded_pixels as f64/(u64::from(width)*u64::from(height))as f64,plan_bytes:plan.estimated_bytes,reserved_bytes:plan.estimated_bytes.saturating_sub(FIXED_BYTES).saturating_sub(max_pixels*BAND_BYTES_PER_PIXEL),completed_submits:gpu.thread_submits().saturating_sub(submits),..GpuWorkProgress::default()});
   let dispatch=Instant::now();
   let out=gpu.physical_blur_axis_with_context(v,w,h,sigma,axis==crate::gpu_spatial::Axis::Horizontal,max_pixels*64+1024*1024,
    &mut||!(*cancellation.borrow_mut())(),Some((component,channel))).ok_or_else(||std::io::Error::new(if (*cancellation.borrow_mut())(){std::io::ErrorKind::Interrupted}else{std::io::ErrorKind::Other},"GPU physical pass failed"))?;
   record_io(if axis==Axis::Horizontal {16} else {17},dispatch);
   report_main_tile(progress,"gpu_tiled_chain",u64::from(*index),u64::from(total),*index,total,fraction);
   Ok(out)
  }).map_err(io)?;
 record_io(12, at);
 TILE_IO_MS.with(|cell| {
     let mut io=cell.get();
     io[19]+=spatial_metrics.accumulation.as_secs_f64()*1000.;
     cell.set(io);
 });
 drop(_scattered);
 let _physical=OutputGuard{path:physical.clone(),keep:false};

 let (r2,w2)=render_tiles(pipe,gpu,writes,fields,&physical,output,width,height,0,plan,None,TilePhase::PostHalationRaw,1.,index,total,fraction,submits,start,cancelled,progress,&mut None,&mut "not_applicable",cache,None,None,false)?;
 Ok((r1+r2+spatial_metrics.bytes_read,w1+w2+spatial_metrics.bytes_written,scratch))
}

/// A completed prepass releases construction scratch, not the physical PSF
/// needed by the full render. Without external fields, construction already
/// includes those kernels and must not be charged a second time.
fn full_field_reservation(retained:Option<u64>,construction:u64,early:u64,kernels:u64)->Option<u64> {
    let fields=match retained {Some(bytes)=>bytes.checked_add(kernels)?,None=>construction};
    fields.checked_add(early)
}

/// A cold/replayed FilmLog prefix still owns physical PSF kernels. A suffix
/// starts after those kernels and must not reserve or run them a second time.
fn split_field_reservations(retained:u64,suffix_retained:u64,early:u64,kernels:u64)->Option<(u64,u64)> {
    Some((retained.checked_add(early)?.checked_add(kernels)?,suffix_retained.checked_add(early)?))
}

fn checkpoint_configuration(
    algorithm: &str, film: &str, paper: &str, params: &RuntimeParams, brightness: f64,
) -> Result<String> {
    serde_json::to_string(&(algorithm, film, paper, params, brightness))
        .map_err(|_| err("INVALID_PARAMETERS"))
}

fn open_gpu_checkpoint(
    root: &Path, identity: Identity, film: &str, paper: &str, params: &RuntimeParams,
    brightness: f64, cancelled: &mut impl FnMut() -> bool,
) -> Result<(Checkpoints, &'static str)> {
    let path = root.join(GPU_CHECKPOINT_DIR);
    // Older plans could drop the active DIR tail at tile seams when
    // the core radius was zero. Never restore those pre-fix pixels.
    let dir=&params.film_render.dir_couplers;
    let compatible=!(dir.active && dir.diffusion_size_um==0. &&
        dir.diffusion_tail_weight>0. && dir.diffusion_tail_um>0.);
    if compatible && !path.join("manifest.json").try_exists().map_err(io)? {
        // A completed prior job keeps its own identity. New work,
        // global fields, FilmLog and encoded payloads always use v10.
        for (dir, algorithm) in [(V9_DIR, V9_ALGORITHM),
                                 (PREVIOUS_GPU_CHECKPOINT_DIR, PREVIOUS_GPU_ALGORITHM)] {
        let previous_path = root.join(dir);
        if previous_path.join("manifest.json").try_exists().map_err(io)? {
            let previous = checkpoint_configuration(algorithm, film, paper, params, brightness)?;
            match Checkpoints::open(&previous_path, identity.with_configuration(previous).map_err(io)?, cancelled) {
                Ok(checkpoint) if checkpoint.stage() == 6 => return Ok((checkpoint, algorithm)),
                Ok(_) => {},
                Err(e) if matches!(e.kind(), std::io::ErrorKind::InvalidData | std::io::ErrorKind::NotFound) => {},
                Err(e) => return Err(io(e)),
            }
        }
        }
    }
    let legacy_path = root.join(LEGACY_GPU_CHECKPOINT_DIR);
    if compatible && !path.join("manifest.json").try_exists().map_err(io)?
        && legacy_path.join("manifest.json").try_exists().map_err(io)?
    {
        // Recover completed pixels for this job using their original identity.
        // Current renders always commit to the current namespace.
        let mut legacy_params = params.clone();
        for (algorithm, mode) in [
            (LEGACY_GPU_ALGORITHM, GpuRenderMode::Reference),
            (LEGACY_GPU_ALGORITHM, GpuRenderMode::Optimized),
            (LEGACY_GPU_ALGORITHM, GpuRenderMode::Fast),
            (LEGACY_MULTISCALE_ALGORITHM, GpuRenderMode::Optimized),
        ] {
            cancel(cancelled)?;
            legacy_params.gpu_render_mode = mode;
            let config = checkpoint_configuration(algorithm, film, paper, &legacy_params, brightness)?;
            let legacy_identity = identity.with_configuration(config).map_err(io)?;
            match Checkpoints::open(&legacy_path, legacy_identity, cancelled) {
                Ok(checkpoint) if checkpoint.stage() == 6 => return Ok((checkpoint, algorithm)),
                Ok(_) => break,
                Err(e) if matches!(e.kind(), std::io::ErrorKind::InvalidData | std::io::ErrorKind::NotFound) => {},
                Err(e) => return Err(io(e)),
            }
        }
    }
    let checkpoint = Checkpoints::open(&path, identity, cancelled).map_err(|e| {
        if e.kind() == std::io::ErrorKind::InvalidData { err("CHECKPOINT_INVALID") } else { io(e) }
    })?;
    Ok((checkpoint, ALGORITHM))
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn export(spectral_cache:Option<&spektrafilm_core::prepared_spectral::PreparedSpectralCache>,params:&RuntimeParams,film_stock:&str,paper_stock:&str,film:&Profile,paper:&Profile,data_dir:&Path,input:&Path,output:&Path,checkpoint_dir:Option<&Path>,allow_committed_output:bool,width:u32,height:u32,budget:u32,brightness:f64,cancelled:&mut impl FnMut()->bool,progress:&mut dyn ProgressSink,early_preview:&mut Option<crate::early_negative_preview::PreviewHandle>)->Result<StreamedMetrics> {
    let mut late = None;
    let mut metrics = export_impl(spectral_cache,params,film_stock,paper_stock,film,paper,data_dir,input,output,checkpoint_dir,allow_committed_output,width,height,budget,brightness,cancelled,progress,None,early_preview,&mut late)?;
    // Tile, field, writer, and checkpoint scratch have all dropped. Use
    // spare space in this permit only. The worker never delays publication.
    if let (Some(candidate),Some(dir)) = (late,checkpoint_dir.and_then(Path::parent)) {
        if !cancelled() {
            let at=Instant::now();
            *early_preview = candidate.start(input,dir,width,height);
            metrics.stages.push(StageMetrics{stage:"negative_preview_retry",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
        }
    }
    Ok(metrics)
}
#[cfg(test)]
#[allow(clippy::too_many_arguments)]
fn export_with_split(params:&RuntimeParams,film_stock:&str,paper_stock:&str,film:&Profile,paper:&Profile,data_dir:&Path,input:&Path,output:&Path,checkpoint_dir:Option<&Path>,width:u32,height:u32,budget:u32,brightness:f64,cancelled:&mut impl FnMut()->bool,progress:&mut dyn ProgressSink,force_split:Option<bool>)->Result<StreamedMetrics> {
    export_impl(None,params,film_stock,paper_stock,film,paper,data_dir,input,output,checkpoint_dir,false,width,height,budget,brightness,cancelled,progress,force_split,&mut None,&mut None)
}
/// Only called on a fresh checkpoint directory. No Android callbacks, cache
/// lookups or mutable output can escape to the identity worker.
fn with_input_identity<T>(
    data: &Path, input: &Path, width: u32, height: u32, configuration: String,
    run: impl FnOnce() -> T, failed: impl FnOnce(&T) -> bool,
) -> (T, std::io::Result<(Identity, f64)>, Instant) {
    use std::sync::atomic::{AtomicBool, Ordering};
    let stop = AtomicBool::new(false);
    let mut result = None;
    let (work, finished) = rayon::in_place_scope(|scope| {
        let dest = &mut result;
        let abort = &stop;
        scope.spawn(move |_| {
            *dest = Some(Identity::new_timed(data, input, width, height, configuration,
                &mut || abort.load(Ordering::Relaxed)));
        });
        let work = run();
        if failed(&work) { stop.store(true, Ordering::Relaxed); }
        (work, Instant::now())
    });
    (work, result.unwrap_or_else(|| Err(std::io::ErrorKind::Other.into())), finished)
}

/// Runs `Identity::new_timed` on the current bounded rayon thread pool so
/// fast prepasses (e.g. CineStill headroom front_strips) never stall waiting
/// for source hashing when a subsequent `render_prefix` can absorb the tail.
/// Always joins on drop so no task outlives `export_impl`.
struct PendingIdentity<'a> {
    root: &'a Path,
    stop: std::sync::Arc<std::sync::atomic::AtomicBool>,
    rx: Option<std::sync::mpsc::Receiver<std::io::Result<(Identity, f64)>>>,
}

impl<'a> PendingIdentity<'a> {
    fn spawn(root: &'a Path, data: &Path, input: &Path, width: u32, height: u32, configuration: String) -> Self {
        use std::sync::{Arc, atomic::{AtomicBool, Ordering}, mpsc::sync_channel};
        let stop = Arc::new(AtomicBool::new(false));
        let abort = Arc::clone(&stop);
        let data = data.to_path_buf();
        let input = input.to_path_buf();
        let (tx, rx) = sync_channel(1);
        rayon::spawn(move || {
            let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                Identity::new_timed(
                    &data,
                    &input,
                    width,
                    height,
                    configuration,
                    &mut || abort.load(Ordering::Relaxed),
                )
            }))
            .unwrap_or_else(|_| Err(std::io::Error::other("identity worker panicked")));
            let _ = tx.send(res);
        });
        Self { root, stop, rx: Some(rx) }
    }

    fn join(mut self) -> (&'a Path, std::io::Result<(Identity, f64)>, f64) {
        let wait_start = Instant::now();
        let res = self
            .rx
            .take()
            .and_then(|rx| rx.recv().ok())
            .unwrap_or_else(|| Err(std::io::ErrorKind::Other.into()));
        let tail_ms = wait_start.elapsed().as_secs_f64() * 1000.;
        (self.root, res, tail_ms)
    }
}

impl Drop for PendingIdentity<'_> {
    fn drop(&mut self) {
        if let Some(rx) = self.rx.take() {
            self.stop.store(true, std::sync::atomic::Ordering::Release);
            let _ = rx.recv();
        }
    }
}

#[derive(Clone,Copy,Debug)]
struct Layout {
    fields_bytes:u64,
    kernels:u64,
    serial_dual:bool,
    defer_print:bool,
    disk_diffusion:bool,
    disk_window_pixels:u64,
    disk_reservation:u64,
}

/// Compute construction and consumer budgets before any output is created.
/// Only the optional, expensive split consults free space at this point.
#[allow(clippy::too_many_arguments)]
fn prepass_layout(pipe:&Pipeline, [width,height]:[u32;2], halo:u32, budget:u32,binding:u64,
    [cam,print]:[&Option<spektrafilm_gpu::DiffusionGpuPlan>;2], force_split:Option<bool>,
    free:impl FnOnce()->Option<u64>)->Result<Layout> {
    let mem=||err("GPU_MEMORY_BUDGET");
    let kernels=pipe.gpu_halation_working_bytes(width,height).ok_or_else(mem)?;
    let sizes=[cam,print].map(|p|p.as_ref().map_or(0,|p|u64::from(p.small_w)*u64::from(p.small_h)));
    let combined=(sizes[0]+sizes[1])*192+kernels;
    let budget_bytes=u64::from(budget)<<20;
    let preserve_whole=whole_resident(width,height,budget,binding,combined);
    let serial_dual=cam.is_some() && print.is_some() && !preserve_whole;
    let resident_fields=if serial_dual {
        pipe.gpu_preview_diffusion_working_bytes(width,height).ok_or_else(mem)?
    } else {combined};
    let disk_needed=sizes.iter().any(|n|n*12>binding.saturating_mul(9)/10)
        || FIXED_BYTES+resident_fields+BAND_BYTES_PER_PIXEL>budget_bytes;
    let stage_eligible=print.is_some() && !pipe.params.io.scan_film && !pipe.film.is_omitted()
        && !pipe.print.is_omitted() && pipe.donor_grain.is_none()
        && !pipe.params.gpu_render_mode.is_reference() && force_split!=Some(false);
    let defer_print=stage_eligible && (disk_needed || match tile_plan(width,height,halo,budget,binding,resident_fields) {
        Err(_) => true,
        Ok(p) => !p.whole && tile_cost(width,height,halo,p.width,p.rows).expanded_pixels
            >=8*u64::from(width)*u64::from(height) && combo::disk_fits(width,height,free()),
    });
    #[cfg(test)] let defer_print=defer_print || stage_eligible && FORCE_DISK_DIFFUSION.with(|v|v.get());
    let disk_diffusion=(cam.is_some() || print.is_some()) && (disk_needed || defer_print);
    #[cfg(test)] let disk_diffusion=disk_diffusion||FORCE_DISK_DIFFUSION.with(|v|v.get());
    let disk_window_pixels=budget_bytes/BAND_BYTES_PER_PIXEL;
    let disk_reservation=if disk_diffusion {
        let [camera,enlarger]=sizes.map(|n|n.min(disk_window_pixels)*36);
        // In a deferred print the camera has been released. Keep the
        // negative capture allowance through the second field pass.
        kernels + if defer_print {camera.max(enlarger)+(8<<20)} else {camera+enlarger}
    } else {0};
    let fields_bytes=if disk_diffusion {disk_reservation} else {resident_fields};
    Ok(Layout {fields_bytes,kernels,serial_dual,defer_print,disk_diffusion,disk_window_pixels,disk_reservation})
}

#[allow(clippy::too_many_arguments)]
fn export_impl(spectral_cache:Option<&spektrafilm_core::prepared_spectral::PreparedSpectralCache>,params:&RuntimeParams,film_stock:&str,paper_stock:&str,film:&Profile,paper:&Profile,data_dir:&Path,input:&Path,output:&Path,checkpoint_dir:Option<&Path>,allow_committed_output:bool,width:u32,height:u32,budget:u32,brightness:f64,mut cancelled:&mut dyn FnMut()->bool,progress:&mut dyn ProgressSink,force_split:Option<bool>,early_preview:&mut Option<crate::early_negative_preview::PreviewHandle>,late_preview:&mut Option<crate::early_negative_preview::LatePreview>)->Result<StreamedMetrics> {
    // Avoid cloning the complete export and all its GPU passes in the
    // binary for every caller's cancellation and progress closure types.
    let cancelled = &mut cancelled;
    let start=Instant::now();cancel(cancelled)?;
    // Disarmed until this invocation successfully creates the final output.
    let mut output_guard=OutputGuard{path:output.to_owned(),keep:true};
    // Checkpoint configuration explicitly includes the algorithm. CPU manifests
    // live one level above and are selected before this entry is called.
    let mut input_ms=0.;
    let mut current_identity=None;
    let mut fresh_job=None;
    let pitch_hint=params.camera.pixel_size_um_override
        .unwrap_or(params.camera.film_format_mm*1000./width.max(height) as f32);
    let format_bits=pitch_hint.to_bits();
    let cam_diff_active = params.camera.diffusion_filter.active
        && spektrafilm_model::diffusion::diffusion_gpu_plan(
            &params.camera.diffusion_filter.to_model(), f64::from(pitch_hint), width, height,
        ).is_some();
    let enl_diff_active = !params.io.scan_film
        && params.enlarger.diffusion_filter.active
        && spektrafilm_model::diffusion::diffusion_gpu_plan(
            &params.enlarger.diffusion_filter.to_model(), f64::from(pitch_hint), width, height,
        ).is_some();
    let field_hint=crate::export_reuse::CacheHint {
        width,
        height,
        film_stock: film_stock.to_owned(),
        format_bits,
        camera_diffusion: cam_diff_active,
        enlarger_diffusion: enl_diff_active,
    };
    let prefix_hint=crate::film_log_reuse::PrefixHint {
        width,
        height,
        film_stock: film_stock.to_owned(),
        format_bits,
        exposure_bits: params.camera.exposure_compensation_ev.to_bits(),
        camera_diffusion: params.camera.diffusion_filter.active,
        auto_exposure: params.camera.auto_exposure,
    };
    // Ultra HDR's auxiliary render has no checkpoint of its own. Revalidate
    // the frozen linear source and profile tree before borrowing anything.
    let companion=checkpoint_dir.is_none() && params.io.preserve_output_highlights
        && crate::export_reuse::disk_reserve().is_some()
        && (!crate::film_log_reuse::definitely_empty() || !crate::export_reuse::definitely_empty());
    if companion {
        let (identity,ms)=Identity::new_timed(data_dir,input,width,height,
            "hdr-companion".into(),cancelled).map_err(io)?;
        current_identity=Some(identity);
        input_ms=ms;
    }
    let (mut checkpoints, checkpoint_algorithm)=if let Some(root)=checkpoint_dir {
        if !root.exists(){fs::create_dir(root).map_err(io)?;}
        if !fs::symlink_metadata(root).map_err(io)?.is_dir(){return Err(err("CHECKPOINT_INVALID"));}
        let config=checkpoint_configuration(ALGORITHM,film_stock,paper_stock,params,brightness)?;
        // A prepass can hide the source hash. Without a prepass, require
        // a free fourth worker and a guaranteed FilmLog cache miss as well.
        let has_prepass_hint = params.camera.diffusion_filter.active
            || params.film_render.halation.boost_ev != 0.
            || params.film_render.halation.headroom_active();
        let cold = force_split.is_none()
            && u64::from(width) * u64::from(height) >= 2_097_152
            && rayon::current_thread_index().is_some() && rayon::current_num_threads() >= 3
            && (has_prepass_hint
                || (rayon::current_num_threads() >= 4
                    && crate::film_log_reuse::definitely_misses(&prefix_hint)))
            && fs::read_dir(root).is_ok_and(|mut entries| entries.next().is_none())
            && crate::export_reuse::definitely_misses(&field_hint);
        if cold {
            Identity::validate_source(input, width, height, &config).map_err(io)?;
            fresh_job = Some((root, config));
            (None, ALGORITHM)
        } else {
            let (identity,ms)=Identity::new_timed(data_dir,input,width,height,config,cancelled).map_err(io)?;
            input_ms=ms;
            current_identity=Some(identity.clone());
            let (checkpoint, version)=open_gpu_checkpoint(root,identity,film_stock,paper_stock,params,brightness,cancelled)?;
            (Some(checkpoint),version)
        }
    }else{(None,ALGORITHM)};
    if let Some(c)=checkpoints.as_ref().filter(|c|c.stage()==6) {
        progress.begin_stage(6,1,"output");progress.begin_work("output");
        let direct_committed = allow_committed_output
            .then(|| c.stage6_plane_path())
            .flatten()
            .filter(|_| checkpoint_algorithm == ALGORITHM);
        let (pixels_source, written_bytes) = if let Some(committed) = direct_committed.as_ref() {
            (committed.as_path(), 0)
        } else {
            restore_output(c,output,cancelled)?;
            output_guard.keep=false;
            (output, width as u64*height as u64*12)
        };
        cancel(cancelled)?;progress.end_work();progress.finish_stage();
        let mut gpu=crate::adreno::AdrenoDensityBackend::with_enabled(false).diagnostics();gpu.requested=true;gpu.reason="gpu_checkpoint_restored".into();gpu.accelerated_stage="tiled-chain";
        if let Err(e)=crate::scan_preview::publish_restored_from(output,pixels_source,width,height,&params.io.output_color_space,cancelled){if e.kind()==std::io::ErrorKind::Interrupted{return Err(io(e));}}
        output_guard.keep=true;
        let mut metrics=metric(width,height,budget,start,0.,c.metered_ev(),gpu,TilePlan{width:0,rows:0,expanded_width:0,expanded_rows:0,estimated_bytes:0,whole:false},0,written_bytes,vec![]);
        metrics.algorithm=checkpoint_algorithm;
        metrics.committed_output_path = direct_committed;
        return Ok(metrics);
    }
    // A verified cold miss can digest the immutable input concurrently
    // with device setup, optical calibration and the entire front pass.
    // PendingIdentity joins on every error and cancellation exit.
    let mut pending_identity = if fresh_job.is_some() && rayon::current_num_threads() >= 4
        && crate::film_log_reuse::definitely_misses(&prefix_hint) {
        fresh_job.take().map(|(root, config)|
            PendingIdentity::spawn(root, data_dir, input, width, height, config))
    } else { None };
    let identity_ms=start.elapsed().as_secs_f64()*1000.;
    let device_start=Instant::now();
    let gpu=crate::mobile::full_chain_gpu().filter(|g|g.is_healthy()).ok_or_else(||err(if crate::mobile::full_chain_unsupported(){"GPU_UNSUPPORTED_ADAPTER"}else{"GPU_UNAVAILABLE"}))?;
    let descriptors_before = gpu.thread_binding_counts();
    let mut p=params.clone();
    let mut stages=vec![
        StageMetrics{stage:"in_setup_files",elapsed_ms:identity_ms},
        StageMetrics{stage:"in_input_hash",elapsed_ms:input_ms},
        StageMetrics{stage:"in_setup_gpu",elapsed_ms:device_start.elapsed().as_secs_f64()*1000.},
    ];
    let diffusion=p.camera.diffusion_filter.active||(!p.io.scan_film&&p.enlarger.diffusion_filter.active);
    let global_effect=diffusion||p.film_render.halation.boost_ev!=0.||p.film_render.halation.headroom_active();
    let ev=if p.camera.auto_exposure {
        progress.begin_stage(2,1,"auto_exposure");progress.begin_work("auto_exposure");let at=Instant::now();
        let matrix=spektrafilm_core::stages::filming::input_colorspace_to_xyz(&p.io.input_color_space);
        let ev=match p.camera.preview_metered_ev {Some(ev)=>ev,None=>crate::streamed_global::auto_exposure_ev(input,width,height,&p.camera.auto_exposure_method,&matrix,&mut *cancelled).map_err(io)?};
        if !ev.is_finite(){return Err(err("NONFINITE_OUTPUT"));}
        // Keep automatic metering distinct from the user's manual exposure.
        // Pipeline construction uses only manual compensation to calibrate
        // print exposure. Folding AE into it changes the final print brightness.
        // This internal override is the freshly measured full-source EV, not a
        // caller-provided preview measurement (exports reject that override).
        // A pre-imaging export has already verified and metered its separate scene source.
        p.camera.preview_metered_ev=Some(ev);
        progress.end_work();progress.finish_stage();stages.push(StageMetrics{stage:"auto_exposure",elapsed_ms:at.elapsed().as_secs_f64()*1000.});Some(ev)
    }else{None};
    cancel(cancelled)?;
    let pipeline = match spectral_cache.filter(|c| c.stats().enabled) {
        Some(cache) => {
            let revision = spektrafilm_core::prepared_spectral::SpectralAssetRevision::read(
                data_dir, &p.settings.rgb_to_raw_method);
            Pipeline::new_with_spectral_cached_controlled(film.clone(), paper.clone(), p, data_dir,
                cache, revision, || !cancelled())
        }
        None => Pipeline::new_with_spectral(film.clone(), paper.clone(), p, data_dir),
    };
    cancel(cancelled)?;
    let pipe=std::sync::Arc::new(pipeline.map_err(|_|err("PIPELINE_ERROR"))?.with_export_optics());
    let pitch=params.camera.pixel_size_um_override.unwrap_or(params.camera.film_format_mm*1000./width.max(height)as f32);
    let halo=pipe.banded_halo_pixels(pitch);
    use spektrafilm_core::pipeline::disk_diffusion::FieldPass;
    let binding=gpu.max_storage_buffer_binding_size();
    let (camera_plan,enlarger_plan)=pipe.gpu_diffusion_plans(width,height);
    let Layout {fields_bytes,kernels,serial_dual,defer_print,disk_diffusion,disk_window_pixels,disk_reservation}
        = prepass_layout(&pipe,[width,height],halo,budget,binding,
            [&camera_plan,&enlarger_plan],force_split,||output.parent().and_then(crate::export_reuse::free_bytes))?;
    struct DiffusionDirectory(PathBuf);
    impl Drop for DiffusionDirectory{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
    let disk_scratch=if disk_diffusion{[&camera_plan,&enlarger_plan].into_iter().flatten().map(|p|u64::from(p.small_w)*u64::from(p.small_h)*36).sum::<u64>()}else{0};
    #[cfg(unix)] if disk_diffusion {
        use std::os::unix::ffi::OsStrExt;
        let parent=output.parent().ok_or_else(||err("IO_ERROR"))?;
        let path=std::ffi::CString::new(parent.as_os_str().as_bytes()).map_err(|_|err("IO_ERROR"))?;
        let mut stat=std::mem::MaybeUninit::<libc::statvfs>::uninit();
        if unsafe{libc::statvfs(path.as_ptr(),stat.as_mut_ptr())}!=0{return Err(io(std::io::Error::last_os_error()));}
        let stat=unsafe{stat.assume_init()};
        if (stat.f_bavail as u64).saturating_mul(stat.f_frsize as u64)<disk_scratch+64*1024*1024{return Err(err("INSUFFICIENT_STORAGE"));}
    }
    let disk_directory=if disk_diffusion {
        let path=film_log_attempt_path(output).with_extension("diffusion");fs::create_dir(&path).map_err(io)?;Some(DiffusionDirectory(path))
    }else{None};
    let mut disk_peak=0;
    if disk_diffusion {
        let (a,b)=pipe.gpu_diffusion_plans(width,height);
        for p in [a,b].into_iter().flatten(){
            let radius=p.sigmas.iter().map(|s|(3.0_f32*s).ceil().min(256.)as u32).max().unwrap_or(0);
            let b=spektrafilm_core::pipeline::disk_diffusion::plan(p.small_w,p.small_h,radius,budget,gpu.max_storage_buffer_binding_size(),disk_reservation).ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
            disk_peak=disk_peak.max(b.estimated_bytes);
        }
    }
    let preview_bytes=if film.is_omitted(){0}else{crate::early_negative_preview::required_workspace_bytes(&pipe).unwrap_or(u64::MAX)};
    let preview_mib=preview_bytes.checked_add(1024*1024-1).map(|v|v/(1024*1024));
    // Admit the background worker only when both GPU prepass and a possible
    // CPU fallback can retain its full allowance without waiting for it.
    let candidate_fields=fields_bytes.checked_add(preview_bytes);
    let has_preview_room=preview_mib.is_some_and(|m|m<=u64::from(budget.saturating_sub(128)));
    let preview_plans=if !disk_diffusion && !film.is_omitted() && pipe.film.info.film_type=="negative"
        && has_preview_room && checkpoint_dir.and_then(Path::parent).is_some() {
        candidate_fields.and_then(|f|tile_plan(width,height,halo,budget,gpu.max_storage_buffer_binding_size(),fields_bytes).ok()
            .zip(tile_plan(width,height,halo,budget,gpu.max_storage_buffer_binding_size(),f).ok()))
    } else {None};
    let early_admitted=preview_plans.is_some_and(|(a,b)|optional_plan_admitted(width,height,halo,a,b));
    if early_admitted {
        if let Some(dir)=checkpoint_dir.and_then(Path::parent) {
            *early_preview=crate::early_negative_preview::spawn(input,dir,std::sync::Arc::clone(&pipe),width,height,preview_bytes).ok().flatten();
            if early_preview.is_none() {
                *late_preview=crate::early_negative_preview::LatePreview::prepare(dir,&pipe,budget);
            }
        }
    }else if let Some(dir)=checkpoint_dir.and_then(Path::parent) {
        let reason=crate::early_negative_preview::rejected_status(&pipe,disk_diffusion,preview_plans.is_some());
        *late_preview=crate::early_negative_preview::LatePreview::prepare(dir,&pipe,budget);
        let _=crate::negative_preview::mark_current_status(dir,reason,true);
    }
    let prepass_fields=fields_bytes.checked_add(if early_preview.is_some(){preview_bytes}else{0}).ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
    // A full-chain capacity probe must not reject independently bounded Front
    // taps or a later FilmLog split. PrintLinear still needs the spatial halo.
    let resident_probe=tile_plan(width,height,halo,budget,gpu.max_storage_buffer_binding_size(),prepass_fields);
    let prepass=global_effect&&(disk_diffusion||serial_dual||force_split==Some(true)||resident_probe.as_ref().map_or(true,|p|!p.whole));
    let mut front_plan=tile_plan(width,height,0,budget,gpu.max_storage_buffer_binding_size(),prepass_fields)?;
    // Use the bounded prepared GPU reduction without inheriting the
    // preview blur, meter or pitch. Only split rows, never bisect an
    // additional horizontal box. The upper bound includes clipped tails.
    if prepass && !disk_diffusion && enlarger_plan.is_none() && !params.gpu_render_mode.is_reference()
        && camera_plan.as_ref().is_none_or(|p|front_plan.width>=width || front_plan.width%p.d==0)
        && (pipe.params.film_render.halation.headroom_active()
            || pipe.params.film_render.halation.boost_ev != 0.
            || camera_plan.as_ref().is_some_and(|p| (2..=1024).contains(&p.d)))
    {
        let rows = (ZOOM_DISPATCH_PIXELS / u64::from(front_plan.width)) as u32;
        let d=camera_plan.as_ref().map_or(1,|p|p.d.max(1));
        let rows=rows.min(front_plan.rows)/d*d;
        if rows > 0 && rows < front_plan.rows {
            front_plan.rows = rows;
            front_plan.expanded_rows = rows;
            front_plan.whole = false;
        }
    }
    // Front is pointwise. Prepay a second CPU input and upload from the
    // unused part of the same envelope. Never shrink the main render tile.
    use crate::detail::front_strips::{self, Scans};
    let front_pixels=u64::from(front_plan.width)*u64::from(front_plan.rows);
    let front_fixed=FIXED_BYTES+prepass_fields;
    let front_live=front_fixed+front_pixels*BAND_BYTES_PER_PIXEL;
    let spare=(u64::from(budget)<<20).saturating_sub(front_live);
    let highlight=pipe.params.film_render.halation.headroom_active()
        || pipe.params.film_render.halation.boost_ev!=0.;
    let camera_scan=camera_plan.as_ref().is_some_and(|p| (2..=1024).contains(&p.d)
        && p.d<=front_plan.rows && p.d<=front_plan.width);
    let maximum_scan=highlight && width.max(height)>=1024;
    let scans=if prepass && !disk_diffusion && front_plan.width==width && front_plan.rows<height
        && enlarger_plan.is_none() && !params.gpu_render_mode.is_reference()
        && !film.is_omitted() && !paper.is_omitted() && (maximum_scan || camera_scan)
        && front_strips::admitted(spare as usize,true,front_pixels)
        && std::thread::available_parallelism().is_ok_and(|n|n.get()>=4) {
        if maximum_scan && camera_scan {Scans::MaximumThenCamera} else {Scans::Once}
    } else { Scans::Disabled };
    if scans!=Scans::Disabled {
        front_plan.estimated_bytes=front_plan.estimated_bytes.max(front_live+front_pixels*24+(1<<20));
    }
    let print_taps=prepass&&enlarger_plan.is_some();
    let prepass_plan=if print_taps {
        let print_halo=if defer_print {pipe.gpu_split_halo_pixels(pitch).1} else {halo};
        tile_plan(width,height,print_halo,budget,gpu.max_storage_buffer_binding_size(),prepass_fields)?
    }else{front_plan};
    let prepass_peak=if prepass{prepass_plan.estimated_bytes.max(front_plan.estimated_bytes).max(disk_peak)}else{0};
    // A GPU diffusion prepass consumes fresh_job below. For ordinary prints
    // keep it until we know whether there will be a tiled FilmLog prefix.
    let mut prefix_job = if fresh_job.is_some() && !prepass && !disk_diffusion
        && rayon::current_num_threads() >= 4 && crate::film_log_reuse::definitely_misses(&prefix_hint) {
        fresh_job.take()
    } else { None };
    if !prepass || disk_diffusion {
        if let Some((root, config)) = fresh_job.take() {
            let at = Instant::now();
            let (identity, ms) = Identity::new_timed(data_dir,input,width,height,config,cancelled).map_err(io)?;
            current_identity = Some(identity.clone());
            checkpoints = Some(open_gpu_checkpoint(root,identity,film_stock,paper_stock,params,brightness,cancelled)?.0);
            if checkpoints.as_ref().is_some_and(|cp| cp.stage()!=0) {return Err(err("CHECKPOINT_INVALID"));}
            stages[0].elapsed_ms += at.elapsed().as_secs_f64()*1000.;
            stages[1].elapsed_ms = ms;
        }
    }
    let mut setup_ms=start.elapsed().as_secs_f64()*1000.;let submits_before=gpu.thread_submits();
    let mut bytes_read=0u64;
    // Prefix/suffix share one main-render work unit. Split is selected only
    // after construction scratch is gone and retained fields can be charged.
    progress.begin_stage(6,2+u64::from(prepass),"gpu_tiled_chain");
    // A camera-only prepass stops before density, grain, paper and scanner.
    // Bind its effective spectral calibration, source pitch and reduction order.
    // A print field depends on the downstream stages, so it retains the full
    // runtime key except for post-scan highlight preservation.
    let open_fields = |identity: &Identity| {
        let backend = gpu as *const _ as usize;
        let config=if enlarger_plan.is_none() && !film.is_omitted() {
            let prefix=pipe.gpu_film_log_prefix_key("camera-scatter-v1")?;
            serde_json::to_string(&("camera-only-global-fields-v1",ALGORITHM,film_stock,
                prefix,ev.map(f32::to_bits),pitch.to_bits(),backend,gpu.adapter_name(),
                prepass_plan.width,prepass_plan.rows,front_plan.width,front_plan.rows)).ok()?
        } else {
            let mut field_params=pipe.params.clone();
            field_params.io.preserve_output_highlights=false;
            global_fields_configuration(&field_params,film_stock,paper_stock,ev,pitch,
                backend,gpu.adapter_name(),prepass_plan,front_plan)?
        };
        let key=identity.with_configuration(config).ok()?;
        let mut lease = if companion {crate::export_reuse::Lease::matching(data_dir,key)}
        else {crate::export_reuse::Lease::open(data_dir,key)}?;
        lease.set_hint(field_hint.clone());
        Some(lease)
    };
    let mut field_cache=if prepass && !disk_diffusion {current_identity.as_ref().and_then(open_fields)} else {None};
    let mut cache_written=0;
    let mut fields=if prepass {
        let at=Instant::now();
        let restored=field_cache.as_mut().and_then(|cache|cache.load(fields_bytes.saturating_add(std::mem::size_of::<spektrafilm_core::pipeline::DiffusionScatteredFields>()as u64),cancelled));
        cancel(cancelled)?;
        if let Some(fields)=restored {
            progress.begin_work("gpu_diffusion_prepass");progress.end_work();
            stages.push(StageMetrics{stage:"gpu_global_fields_cache_hit",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
            Some(fields)
        }else{
        stages.push(StageMetrics{stage:if fresh_job.is_some() || pending_identity.is_some() {"gpu_global_fields_cache_cold"}else if field_cache.is_some(){"gpu_global_fields_cache_miss"}else{"gpu_global_fields_cache_unavailable"},elapsed_ms:at.elapsed().as_secs_f64()*1000.});
        progress.begin_work("gpu_diffusion_prepass");let at=Instant::now();let mut read_error=None;
        let fields=if let Some(directory)=disk_directory.as_ref(){
            pipe.disk_field_pass(if defer_print{FieldPass::Camera}else{FieldPass::Both},width,height,prepass_plan.width,prepass_plan.rows,
                front_plan.width,front_plan.rows,budget,gpu.max_storage_buffer_binding_size(),disk_reservation,disk_window_pixels,&directory.0,
                |x,y,w,h|match read_rect(input,width,height,x,y,w,h){Ok(v)=>{bytes_read+=w as u64*h as u64*12;Some(v)},Err(e)=>{read_error=Some(e);None}},
                ||!cancelled(),gpu,|done,total|progress.pass("gpu_diffusion_prepass",done,total))
        }else{
            let mut streamed_ms=None;
            let mut build = || {
                let source=match File::open(input) {
                    Ok(f)=>f,Err(e)=>{read_error=Some(io(e));return None;}
                };
                let started=Instant::now();
                let stop=crate::detail::CancellationToken::new();
                let result=front_strips::with_gpu_reader(scans,&source,[width,height],front_pixels,&stop,
                    gpu, |reader| {
                    pipe.export_scattered_fields([width,height],[prepass_plan.width,prepass_plan.rows],
                        [front_plan.width,front_plan.rows],
                        |x,y,w,h|match read_rect(input,width,height,x,y,w,h){
                            Ok(v)=>{bytes_read+=u64::from(w)*u64::from(h)*12;Some(v)},
                            Err(e)=>{read_error=Some(e);None}},
                        ||{if cancelled(){stop.cancel();false}else{true}},gpu,
                        |done,total|progress.pass("gpu_diffusion_prepass",done,total),reader)
                });
                match result {
                    Ok((v,n))=>{bytes_read+=n;if n>0 {streamed_ms=Some(started.elapsed().as_secs_f64()*1000.);} v},
                    Err(crate::detail::DetailError::Cancelled)=>{read_error=Some(err("CANCELLED"));None},
                    Err(crate::detail::DetailError::GpuCompletionUncertain)=>{read_error=Some(err("GPU_COMPLETION_UNCERTAIN"));None},
                    Err(crate::detail::DetailError::GpuExecutionFailed)=>{read_error=Some(err("GPU_EXECUTION_FAILED"));None},
                    Err(_)=>{read_error=Some(err("IO_ERROR"));None},
                }
            };
            let built = if let Some((root, config)) = fresh_job.take() {
                if rayon::current_num_threads() >= 4
                    && crate::film_log_reuse::definitely_misses(&prefix_hint)
                {
                    pending_identity = Some(PendingIdentity::spawn(
                        root, data_dir, input, width, height, config,
                    ));
                    build()
                } else {
                    let (fields, identity_result, finished) = with_input_identity(
                        data_dir, input, width, height, config, build, Option::is_none);
                    if fields.is_some() {
                        cancel(cancelled)?;
                        let (identity, ms) = identity_result.map_err(io)?;
                        let (cp, _) = open_gpu_checkpoint(root,identity.clone(),film_stock,paper_stock,
                            params,brightness,cancelled)?;
                        if cp.stage()!=0 {return Err(err("CHECKPOINT_INVALID"));}
                        field_cache = open_fields(&identity);
                        current_identity = Some(identity);
                        checkpoints = Some(cp);
                        stages.push(StageMetrics{stage:"in_input_worker",elapsed_ms:ms});
                        stages.push(StageMetrics{stage:"in_input_tail",elapsed_ms:finished.elapsed().as_secs_f64()*1000.});
                    }
                    fields
                }
            } else {
                build()
            };
            if let Some(elapsed_ms)=streamed_ms {stages.push(StageMetrics{stage:"in_front_streamed",elapsed_ms});}
            built
        };
        if let Some(e)=read_error{return Err(e);}cancel(cancelled)?;
        // Disk construction failures are terminal: never turn storage/short-read
        // failures into a misleading GPU-to-CPU retry. Cancellation and input
        // read errors were already propagated above; backend panics retain the
        // existing uncertain-completion protection in streamed.rs.
        let fields=fields.ok_or_else(||err(if disk_diffusion{"IO_ERROR"}else{"GPU_EXECUTION_FAILED"}))?;
        progress.end_work();stages.push(StageMetrics{stage:if disk_diffusion{"gpu_diffusion_disk_prepass"}else{"gpu_diffusion_prepass"},elapsed_ms:at.elapsed().as_secs_f64()*1000.});
        if pending_identity.is_none() {
            let at=Instant::now();
            cache_written=field_cache.as_mut().map_or(0,|cache|cache.stage(&fields,cancelled));
            cancel(cancelled)?;
            stages.push(StageMetrics{stage:if cache_written>0{"gpu_global_fields_cache_staged"}else{"gpu_global_fields_cache_not_stored"},elapsed_ms:at.elapsed().as_secs_f64()*1000.});
        }
        Some(fields)
        }
    }else{None};
    cancel(cancelled)?;
    // The prepass construction peak is gone. Charge its retained fields on
    // the main pass, plus its physical kernels and optional negative buffers.
    let retained=match fields.as_ref(){Some(f)=>Some(f.retained_working_bytes().ok_or_else(||err("GPU_MEMORY_BUDGET"))?),None=>None};
    let early_live=early_preview.as_ref().is_some_and(|h|h.running.load(std::sync::atomic::Ordering::Acquire));
    let main_fields=full_field_reservation(retained,fields_bytes,if early_live{preview_bytes}else{0},kernels)
        .ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
    let full_plan=tile_plan(width,height,halo,budget,gpu.max_storage_buffer_binding_size(),main_fields);
    let mut negative=if !pipe.film.is_omitted() && pipe.film.info.film_type=="negative" && checkpoint_dir.and_then(Path::parent).is_some() {
        crate::negative_preview::GpuDensityAssembly::new(width,height)
    }else{None};
    let original_split=defer_print || choose_main_split(width,height,halo,&full_plan,force_split)?;
    // Leave forced validation routes, disk-backed diffusion, and physical
    // back-reflection on their own planners. A split must not introduce a
    // missing global prepass. Optional improvements only affect tiled prints.
    let adaptive = force_split.is_none() && !pipe.params.gpu_render_mode.is_reference()
        && !disk_diffusion && (!global_effect || prepass)
        && !pipe.film.is_omitted() && !paper.is_omitted()
        && (!pipe.params.io.scan_film || pipe.can_finish_export_on_device())
        && pipe.gpu_physical_components(width,height).is_none();
    let binding = gpu.max_storage_buffer_binding_size();
    let added_split = if adaptive && !original_split && width.min(height) >= 1152 {
        full_plan.as_ref().ok().and_then(|&full| combo::split_reservation(
            width,height,halo,pipe.gpu_split_halo_pixels(pitch),full,
            budget,binding,main_fields,negative.as_ref(),
        )).filter(|_| combo::disk_fits(width,height,output.parent().and_then(crate::export_reuse::free_bytes)))
    } else { None };
    let split = original_split || added_split.is_some();
    let spatial=split && pipe.gpu_physical_components(width,height).is_some();
    if !split || (!adaptive && !spatial) || defer_print || disk_diffusion {
        if let Some(pending) = pending_identity.take() {
            cancel(cancelled)?;
            let (root, identity_result, tail_ms) = pending.join();
            let (identity, ms) = identity_result.map_err(io)?;
            let (cp, _) = open_gpu_checkpoint(root,identity.clone(),film_stock,paper_stock,
                params,brightness,cancelled)?;
            if cp.stage() != 0 { return Err(err("CHECKPOINT_INVALID")); }
            field_cache = open_fields(&identity);
            if let Some(f) = fields.as_ref() {
                let st = Instant::now();
                cache_written = field_cache.as_mut().map_or(0, |cache| cache.stage(f, cancelled));
                cancel(cancelled)?;
                stages.push(StageMetrics{stage:if cache_written>0{"gpu_global_fields_cache_staged"}else{"gpu_global_fields_cache_not_stored"},elapsed_ms:st.elapsed().as_secs_f64()*1000.});
            }
            checkpoints = Some(cp);
            current_identity = Some(identity);
            stages.push(StageMetrics{stage:"in_input_worker",elapsed_ms:ms});
            stages.push(StageMetrics{stage:"in_input_tail",elapsed_ms:tail_ms});
        }
        if let Some((root, config)) = prefix_job.take() {
            let at = Instant::now();
            let (identity, ms) = Identity::new_timed(data_dir,input,width,height,config,cancelled).map_err(io)?;
            let (cp, _) = open_gpu_checkpoint(root,identity.clone(),film_stock,paper_stock,
                params,brightness,cancelled)?;
            if cp.stage() != 0 { return Err(err("CHECKPOINT_INVALID")); }
            checkpoints = Some(cp);
            current_identity = Some(identity);
            let elapsed = at.elapsed().as_secs_f64()*1000.;
            setup_ms += elapsed;
            stages[0].elapsed_ms += elapsed;
            stages[1].elapsed_ms = ms;
        }
    }
    // For split rendering this is a real prefix plan, not a dummy full plan.
    // Both phases are checked again below with exact optional reservations.
    let mut plan=if split {
        let (legacy_halo,_)=pipe.gpu_split_halo_pixels(pitch);
        let prefix_halo=if spatial{pipe.gpu_scattered_raw_halo(width,height)}else{legacy_halo};
        tile_plan(width,height,prefix_halo,budget,gpu.max_storage_buffer_binding_size(),main_fields)?
    }else{full_plan?};
    if fields.is_some(){plan.whole=false;}
    let mut exact_unavailable=if pipe.film.is_omitted(){"not_applicable"}else if pipe.film.info.film_type=="negative" {"skipped_budget"}else{"not_applicable"};
    if let Some(assembly)=negative.as_ref().filter(|_|!split) {
        let mut reserve=assembly.peak_reservation(plan.width,plan.rows).unwrap_or(u64::MAX);
        let mut chosen=None;
        for _ in 0..8 {
            let Some(with_preview)=main_fields.checked_add(reserve) else {break};
            let Ok(mut candidate)=tile_plan(width,height,halo,budget,gpu.max_storage_buffer_binding_size(),with_preview) else {break};
            // Never change a whole-frame global-effect export into tiles after
            // its prepass decision: that would require fields not computed.
            if global_effect && !prepass && !candidate.whole {exact_unavailable="skipped_grid";break;}
            if fields.is_some(){candidate.whole=false;}
            let Some(actual)=assembly.peak_reservation(candidate.width,candidate.rows) else {break};
            if actual<=reserve {if optional_plan_admitted(width,height,halo,plan,candidate){chosen=Some(candidate);}else{exact_unavailable="skipped_grid";}break;}
            reserve=actual;
        }
        if let Some(candidate)=chosen {
            plan=candidate;exact_unavailable="failed";
            let old=negative.as_ref().and_then(|a|a.peak_reservation(plan.width,plan.rows)).unwrap_or(0);
            negative=negative.take().and_then(|a|a.upgrade_for_plans(&[(plan.width,plan.rows,plan.estimated_bytes)],u64::from(budget)*1024*1024));
            if let Some(new)=negative.as_ref().and_then(|a|a.peak_reservation(plan.width,plan.rows)) {plan.estimated_bytes+=new.saturating_sub(old);}
        }else{negative=None;}
    }
    let mut tile_index=0;let mut main_fraction=0;
    let mut written=0u64;
    let mut scratch_peak=0u64;
    let io_start=TILE_IO_MS.with(|c|c.get());
    let counts_before = IO_COUNTS.with(|c| c.get());
    let gpu_before = spektrafilm_gpu::wgpu_backend::tile_metrics::snapshot();
    let prepass_submits = gpu.thread_submits().saturating_sub(submits_before);
    let mut prefix_submits = 0;
    let transfer_start=gpu.thread_transfer_ms();
    let tile_start=gpu.thread_tile_ms();
    let mut film_log_cache=None;
    let mut film_log_guard=None;
    let mut output_writer=None;
    let mut scan_sampler = crate::scan_preview::path(output)
        .and_then(|_| crate::scan_preview::TileSampler::new(width, height, &params.io.output_color_space).ok());
    // Deferred print and disk diffusion need their own full memory plans.
    #[cfg(not(feature = "resource-audit"))]
    let phase_scope = (split && !defer_print && !disk_diffusion).then(|| gpu.export_phase_scope());
    let mut reported_plan;
    let mut writes = WriteBudget::new(budget);
    if split {
        let (legacy_halo,suffix_halo)=pipe.gpu_split_halo_pixels(pitch);
        let prefix_halo=if spatial{pipe.gpu_scattered_raw_halo(width,height)}else{legacy_halo};
        let retained=match fields.as_ref(){Some(f)=>f.retained_working_bytes().ok_or_else(||err("GPU_MEMORY_BUDGET"))?,None=>0};

        // Compute the future suffix reservation without cloning its global fields.
        let camera=fields.as_mut().and_then(|f|f.camera.take());
        let suffix_retained=match fields.as_ref(){Some(f)=>f.retained_working_bytes().ok_or_else(||err("GPU_MEMORY_BUDGET"))?,None=>0};
        let suffix_retained=if defer_print {
            let window=enlarger_plan.as_ref().ok_or_else(||err("GPU_EXECUTION_FAILED"))?;
            suffix_retained+(u64::from(window.small_w)*u64::from(window.small_h)).min(disk_window_pixels)*36
        }else{suffix_retained};
        if let Some(ref mut f)=fields {f.camera=camera;}
        let early_reserve=if early_live{preview_bytes}else{0};
        let (prefix_fields,suffix_fields)=split_field_reservations(retained,suffix_retained,early_reserve,kernels)
            .ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
        let split_plans=|reserve:u64,suffix_reserve:u64|->Result<(TilePlan,TilePlan)>{
            let mut a=tile_plan(width,height,prefix_halo,budget,gpu.max_storage_buffer_binding_size(),prefix_fields.checked_add(reserve).ok_or_else(||err("GPU_MEMORY_BUDGET"))?)?;
            let mut b=tile_plan(width,height,suffix_halo,budget,gpu.max_storage_buffer_binding_size(),suffix_fields.checked_add(suffix_reserve).ok_or_else(||err("GPU_MEMORY_BUDGET"))?)?;
            a.whole=false;b.whole=false;
            #[cfg(test)]
            tests::FILMLOG_TEST_CORE_ROWS.with(|rows|{if let Some(rows)=rows.get(){a.rows=a.rows.min(rows);b.rows=b.rows.min(rows);}});
            Ok((a,b))
        };
        let make_plans=|reserve|split_plans(reserve,reserve);
        let baseline=make_plans(0)?;
        let physical_capacity=|a:TilePlan,b:TilePlan|!spatial || u64::from(b.expanded_width)*u64::from(b.expanded_rows)>=u64::from(a.expanded_width)*u64::from(a.expanded_rows);
        let affordable=|a,b|physical_capacity(baseline.0,a)&&optional_plan_admitted(width,height,prefix_halo,baseline.0,a)&&optional_plan_admitted(width,height,suffix_halo,baseline.1,b);
        let mut chosen=None;
        if let Some(assembly)=negative.as_ref() {
            let mut reserve=added_split.unwrap_or_else(||
                assembly.peak_reservation(plan.width,plan.rows).unwrap_or(u64::MAX));
            for _ in 0..8 {
                let Ok((a,b))=make_plans(reserve) else{break};
                let Some(actual)=assembly.peak_reservation(a.width,a.rows).zip(assembly.peak_reservation(b.width,b.rows)).map(|(a,b)|a.max(b)) else{break};
                if actual<=reserve {if added_split.is_some() || affordable(a,b){chosen=Some((a,b));exact_unavailable="failed";}else{exact_unavailable="skipped_grid";}break;}
                reserve=actual;
            }
            if chosen.is_none(){negative=None;}
        }
        let (cold_prefix,cold_suffix)=match chosen{Some(p)=>p,None=>make_plans(0)?};
        let (mut prefix,mut suffix)=(cold_prefix,cold_suffix);
        let proof_shape = |a: TilePlan| {
            let bands_mode = spatial && spatial_bands_plan(&pipe, width, height, a).is_some();
            crate::film_log_reuse::Shape {
                width,
                height,
                core_width: a.width,
                core_rows: if bands_mode { 1 } else { a.rows },
            }
        };
        // Stream proofs with the prefix. A cache miss never allocates the
        // proof vector, nor does it keep the camera field in the suffix.
        // A hit instead pays for both, so it can replay corrupted data.
        let mut hit_plan=None;
        if !defer_print && (current_identity.is_some() || prefix_job.is_some() || pending_identity.is_some())
            && crate::export_reuse::disk_reserve().is_some() {
            let rollback=retained.saturating_sub(suffix_retained);
            let mut writer=crate::film_log_reuse::WRITER_BYTES;
            let mut reader=0u64;
            for _ in 0..8 {
                let Ok((a,b))=split_plans(writer,reader) else {break};
                let shape=proof_shape(a);
                let Some(extra)=shape.working_bytes() else{break};
                let capture=|t:TilePlan|negative.as_ref().map_or(Some(0),|v|v.peak_reservation(t.width,t.rows));
                let Some(write_peak)=capture(a).and_then(|n|n.checked_add(crate::film_log_reuse::WRITER_BYTES)) else {break};
                let Some(read_peak)=capture(b).and_then(|n|n.checked_add(extra)).and_then(|n|n.checked_add(rollback)) else {break};
                if write_peak<=writer && read_peak<=reader {
                    if physical_capacity(cold_prefix,a)
                        && optional_plan_admitted(width,height,prefix_halo,cold_prefix,a)
                        && hit_work_is_bounded(width,height,suffix_halo,cold_suffix,b) {
                        prefix=a;
                        hit_plan=Some(b);
                    }
                    break;
                }
                writer=writer.max(write_peak);
                reader=reader.max(read_peak);
            }
            if hit_plan.is_none() {
                stages.push(StageMetrics{stage:"gpu_film_log_cache_rejected_grid",elapsed_ms:0.});
            }
        }
        let mut pending_config = None;
        if hit_plan.is_some() {
            let shape = proof_shape(prefix);
            if let Some(config) = film_log_configuration(&pipe,fields.as_ref(),ev,pitch,gpu as *const _ as usize,
                    gpu.adapter_name(),prefix,prepass_plan,prefix_halo,cancelled) {
                if let Some(identity) = current_identity.as_ref() {
                    film_log_cache = identity.with_configuration(config).ok()
                        .and_then(|key| if companion {
                            crate::film_log_reuse::Lease::matching(data_dir,key,shape)
                        } else {crate::film_log_reuse::Lease::open(data_dir, key, shape)});
                    if let Some(lease) = film_log_cache.as_mut() {
                        lease.set_hint(prefix_hint.clone());
                    }
                } else if prefix_job.is_some() || pending_identity.is_some() {
                    film_log_cache = crate::film_log_reuse::Lease::open_cold(data_dir, shape, Some(prefix_hint.clone()));
                    pending_config = Some(config);
                }
            }
        }
        let at=Instant::now();
        let hit=film_log_cache.as_mut().is_some_and(|cache|cache.load(cancelled));cancel(cancelled)?;
        stages.push(StageMetrics{stage:if hit{"gpu_film_log_cache_hit"}else if film_log_cache.is_some(){"gpu_film_log_cache_miss"}else{"gpu_film_log_cache_unavailable"},elapsed_ms:at.elapsed().as_secs_f64()*1000.});
        if film_log_cache.is_none(){prefix=cold_prefix;}
        let spatial_bands = spatial && spatial_bands_plan(&pipe, width, height, prefix).is_some();
        if hit {
            suffix=hit_plan.ok_or_else(||err("GPU_MEMORY_BUDGET"))?;
            if !optional_plan_admitted(width,height,suffix_halo,cold_suffix,suffix) {
                stages.push(StageMetrics{stage:"gpu_film_log_cache_hit_only",elapsed_ms:0.});
            }
        }
        let old_prefix=negative.as_ref().and_then(|a|a.peak_reservation(prefix.width,prefix.rows)).unwrap_or(0);
        let old_suffix=negative.as_ref().and_then(|a|a.peak_reservation(suffix.width,suffix.rows)).unwrap_or(0);
        negative=negative.take().and_then(|a|a.upgrade_for_plans(&[
            (prefix.width,prefix.rows,prefix.estimated_bytes),
            (suffix.width,suffix.rows,suffix.estimated_bytes),
        ],u64::from(budget)*1024*1024));
        if let Some(a)=negative.as_ref() {
            prefix.estimated_bytes+=a.peak_reservation(prefix.width,prefix.rows).unwrap_or(old_prefix).saturating_sub(old_prefix);
            suffix.estimated_bytes+=a.peak_reservation(suffix.width,suffix.rows).unwrap_or(old_suffix).saturating_sub(old_suffix);
        }
        // A reusable FilmLog lease must keep its regular proof/read grid.
        // Physical bands write the log in complete rows, independently
        // of the scatter grid. Keep their admitted workspace and proof grid
        // unchanged; only the initial camera/scatter dispatches rebalance.
        let prefix_edge = if spatial_bands && force_split.is_none() && !disk_diffusion {
            combo::balance(width,height,prefix_halo,budget,binding,prefix,None,0)
                .filter(|(new,_)| new.estimated_bytes <= prefix.estimated_bytes)
                .map(|(_,grid)|grid)
        } else if !spatial && adaptive && film_log_cache.is_none() {
            combo::balance(width,height,prefix_halo,budget,binding,prefix,None,0)
                .map(|(new,grid)| {prefix=new;grid})
        } else {None};
        let suffix_adaptive = adaptive
            || (spatial
                && force_split.is_none()
                && !pipe.params.gpu_render_mode.is_reference()
                && !disk_diffusion
                && (!global_effect || prepass)
                && !pipe.film.is_omitted()
                && !paper.is_omitted()
                && (!pipe.params.io.scan_film || pipe.can_finish_export_on_device()));
        let edge = if suffix_adaptive && film_log_cache.is_none() {
            combo::balance(width,height,suffix_halo,budget,binding,suffix,negative.as_ref(),added_split.unwrap_or(0))
                .map(|(new,grid)| {suffix=new;grid})
        } else {None};
        let prefix_count = prefix_edge.as_ref().map_or_else(||tile_count(width,height,prefix),
            |e| (e.xs.len()*e.ys.len()) as u32);
        let suffix_count = edge.as_ref().map_or_else(||tile_count(width,height,suffix),
            |e| (e.xs.len()*e.ys.len()) as u32);
        let prefix_passes = if spatial && !spatial_bands { 2 } else { 1 };
        let total=suffix_count+if hit{0}else{prefix_count*prefix_passes+if spatial{spatial_tiles(&pipe,width,height,prefix)?}else{0}};
        let log_path=if hit{film_log_cache.as_ref().unwrap().path()}else{film_log_attempt_path(output)};
        if hit{progress.begin_work("gpu_tiled_chain");}
        if !hit {
            if let Some(cache)=film_log_cache.as_mut(){cache.begin_prefix(cancelled);}
            progress.begin_work("gpu_tiled_chain");let at=Instant::now();
            let before_prefix = gpu.thread_submits();
            let before_wait=gpu.thread_batch_ms()[0];
            let mut build = || render_prefix(&pipe,gpu,&mut writes,fields.as_ref(),input,&log_path,width,height,
                prefix_halo,prefix,prefix_edge.as_ref(),spatial,&mut tile_index,total,&mut main_fraction,submits_before,start,
                cancelled,progress,film_log_cache.as_mut(),None);
            let (r,w,peak) = if let Some((root, config)) = prefix_job.take() {
                let (rendered, identity_result, finished) = with_input_identity(
                    data_dir, input, width, height, config, build, Result::is_err);
                let counts = rendered?;
                // Acquire cleanup ownership before any fallible operation.
                film_log_guard = Some(OutputGuard { path: log_path.clone(), keep: false });
                cancel(cancelled)?;
                let (identity, ms) = identity_result.map_err(io)?;
                let (cp, _) = open_gpu_checkpoint(root,identity.clone(),film_stock,paper_stock,
                    params,brightness,cancelled)?;
                if cp.stage() != 0 { return Err(err("CHECKPOINT_INVALID")); }
                checkpoints = Some(cp);
                if let (Some(cache), Some(config)) = (film_log_cache.as_mut(), pending_config.take()) {
                    // The checkpoint is mandatory. A cache key is optional,
                    // just as for a synchronous lookup or a failed proof writer.
                    if identity.with_configuration(config).and_then(|key| cache.bind_cold(key)).is_err() {
                        film_log_cache = None;
                    }
                }
                stages.push(StageMetrics{stage:"in_input_worker",elapsed_ms:ms});
                stages.push(StageMetrics{stage:"in_input_tail",elapsed_ms:finished.elapsed().as_secs_f64()*1000.});
                counts
            } else {
                let counts = build()?;
                film_log_guard = Some(OutputGuard { path: log_path.clone(), keep: false });
                if let Some(pending) = pending_identity.take() {
                    cancel(cancelled)?;
                    let (root, identity_result, tail_ms) = pending.join();
                    let (identity, ms) = identity_result.map_err(io)?;
                    let (cp, _) = open_gpu_checkpoint(root,identity.clone(),film_stock,paper_stock,
                        params,brightness,cancelled)?;
                    if cp.stage() != 0 { return Err(err("CHECKPOINT_INVALID")); }
                    field_cache = open_fields(&identity);
                    if let Some(f) = fields.as_ref() {
                        let st = Instant::now();
                        cache_written = field_cache.as_mut().map_or(0, |cache| cache.stage(f, cancelled));
                        cancel(cancelled)?;
                        stages.push(StageMetrics{stage:if cache_written>0{"gpu_global_fields_cache_staged"}else{"gpu_global_fields_cache_not_stored"},elapsed_ms:st.elapsed().as_secs_f64()*1000.});
                    }
                    checkpoints = Some(cp);
                    if let (Some(cache), Some(config)) = (film_log_cache.as_mut(), pending_config.take()) {
                        if identity.with_configuration(config).and_then(|key| cache.bind_cold(key)).is_err() {
                            film_log_cache = None;
                        }
                    }
                    stages.push(StageMetrics{stage:"in_input_worker",elapsed_ms:ms});
                    stages.push(StageMetrics{stage:"in_input_tail",elapsed_ms:tail_ms});
                }
                counts
            };
            if let Some(cache)=film_log_cache.as_mut(){cache.finish_prefix(cancelled);}
            bytes_read+=r;written+=w;scratch_peak=scratch_peak.max(peak);
            stages.push(StageMetrics{stage:"gpu_film_log",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
            prefix_submits += gpu.thread_submits().saturating_sub(before_prefix);
            stages.push(StageMetrics{stage:"in_log_wait",elapsed_ms:gpu.thread_batch_ms()[0]-before_wait});
        }
        // Defensive join if pending_identity ever survived a split path.
        if let Some(pending) = pending_identity.take() {
            cancel(cancelled)?;
            let (root, identity_result, tail_ms) = pending.join();
            let (identity, ms) = identity_result.map_err(io)?;
            let (cp, _) = open_gpu_checkpoint(root,identity.clone(),film_stock,paper_stock,
                params,brightness,cancelled)?;
            if cp.stage() != 0 { return Err(err("CHECKPOINT_INVALID")); }
            field_cache = open_fields(&identity);
            if let Some(f) = fields.as_ref() {
                let st = Instant::now();
                cache_written = field_cache.as_mut().map_or(0, |cache| cache.stage(f, cancelled));
                cancel(cancelled)?;
                stages.push(StageMetrics{stage:if cache_written>0{"gpu_global_fields_cache_staged"}else{"gpu_global_fields_cache_not_stored"},elapsed_ms:st.elapsed().as_secs_f64()*1000.});
            }
            checkpoints = Some(cp);
            if let (Some(cache), Some(config)) = (film_log_cache.as_mut(), pending_config.take()) {
                if identity.with_configuration(config).and_then(|key| cache.bind_cold(key)).is_err() {
                    film_log_cache = None;
                }
            }
            stages.push(StageMetrics{stage:"in_input_worker",elapsed_ms:ms});
            stages.push(StageMetrics{stage:"in_input_tail",elapsed_ms:tail_ms});
        }
        // A hit retains its already-prepaid camera fields only for corruption
        // rollback. A cold prefix is complete and can release them immediately.
        if !hit {if let Some(ref mut f)=fields{f.camera=None;f.highlight_max_raw=None;}}
        if defer_print {
            cancel(cancelled)?;
            let at=Instant::now();
            let mut read_error=None;
            let directory=disk_directory.as_ref().ok_or_else(||err("IO_ERROR"))?;
            let built=pipe.disk_field_pass(FieldPass::PrintFromLog,width,height,
                prepass_plan.width,prepass_plan.rows,front_plan.width,front_plan.rows,
                budget,binding,disk_reservation,disk_window_pixels,&directory.0,
                |x,y,w,h|match read_rect(&log_path,width,height,x,y,w,h){
                    Ok(v)=>{bytes_read+=u64::from(w)*u64::from(h)*12;Some(v)},
                    Err(e)=>{read_error=Some(e);None}},
                ||!cancelled(),gpu,|_,_|{});
            cancel(cancelled)?;
            if let Some(e)=read_error {return Err(e);}
            let built=built.filter(|f|f.enlarger.is_some()).ok_or_else(||err("IO_ERROR"))?;
            if built.retained_working_bytes().is_none_or(|n|n>suffix_retained){return Err(err("GPU_MEMORY_BUDGET"));}
            fields=Some(built);
            stages.push(StageMetrics{stage:"in_print_from_log",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
        }
        let capture_edge=negative.as_ref().map(|a|a.edge());
        let at=Instant::now();
        let before_wait=gpu.thread_batch_ms();
        let suffix_result = render_tiles(&pipe,gpu,&mut writes,fields.as_ref(),&log_path,output,width,height,suffix_halo,suffix,edge.as_ref(),TilePhase::FromFilmLog,2f64.powf(brightness),&mut tile_index,total,&mut main_fraction,submits_before,start,cancelled,progress,&mut negative,&mut exact_unavailable,film_log_cache.as_mut(),checkpoints.as_mut().map(|cp|(&mut output_writer,Some(cp))),scan_sampler.as_mut(),allow_committed_output);
        let (r,w)=match suffix_result {
            Err(error) if hit&&error.code=="FILMLOG_CACHE_CORRUPT"=>{
                // render_tiles' owned output guard has removed every partial
                // result. Never publish old sampled density or mixed pixels.
                cancel(cancelled)?;if !gpu.is_healthy(){return Err(err("GPU_EXECUTION_FAILED"));}
                negative=None; // Retire partial capture before allocating its replacement.
                if let Some(edge)=capture_edge{negative=crate::negative_preview::GpuDensityAssembly::with_edge(width,height,edge);}
                scan_sampler = crate::scan_preview::path(output)
                    .and_then(|_| crate::scan_preview::TileSampler::new(width, height, &params.io.output_color_space).ok());
                let cache=film_log_cache.as_mut().unwrap();cache.invalidate();cache.begin_prefix(cancelled);
                stages.push(StageMetrics{stage:"gpu_film_log_cache_corrupt_replayed",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
                let fresh=film_log_attempt_path(output);
                let total=tile_index+tile_count(width,height,prefix)*prefix_passes+tile_count(width,height,suffix)+if spatial{spatial_tiles(&pipe,width,height,prefix)?}else{0};
                let before_retry = gpu.thread_submits();
                let(r,w,peak)=render_prefix(&pipe,gpu,&mut writes,fields.as_ref(),input,&fresh,width,height,prefix_halo,prefix,None,spatial,&mut tile_index,total,&mut main_fraction,submits_before,start,cancelled,progress,Some(&mut *cache),None)?;
                prefix_submits += gpu.thread_submits().saturating_sub(before_retry);
                film_log_guard=Some(OutputGuard{path:fresh.clone(),keep:false});cache.finish_prefix(cancelled);bytes_read+=r;written+=w;scratch_peak=scratch_peak.max(peak);
                if let Some(ref mut f)=fields{f.camera=None;f.highlight_max_raw=None;}
                render_tiles(&pipe,gpu,&mut writes,fields.as_ref(),&fresh,output,width,height,suffix_halo,suffix,None,TilePhase::FromFilmLog,2f64.powf(brightness),&mut tile_index,total,&mut main_fraction,submits_before,start,cancelled,progress,&mut negative,&mut exact_unavailable,Some(&mut *cache),None,scan_sampler.as_mut(),false)?
            },other=>other?,
        };
        bytes_read+=r;written+=w;
        progress.end_work();stages.push(StageMetrics{stage:"gpu_from_film_log",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
        let after_wait=gpu.thread_batch_ms();
        for (i,stage) in ["in_finish_wait","in_density","in_dir","in_grain","in_output"].into_iter().enumerate() {
            stages.push(StageMetrics{stage,elapsed_ms:after_wait[i]-before_wait[i]});
        }
        reported_plan=suffix;reported_plan.estimated_bytes=reported_plan.estimated_bytes.max(prefix.estimated_bytes).max(prepass_peak);
        if film_log_cache.as_ref().is_none_or(|cache|!cache.has_pending()){drop(film_log_guard.take());}
    }else{
        let edge = if adaptive {
            combo::balance(width,height,halo,budget,binding,plan,negative.as_ref(),0)
                .map(|(new,grid)| {plan=new;grid})
        } else {None};
        reported_plan=plan;
        let count = edge.as_ref().map_or_else(||tile_count(width,height,plan),
            |e| (e.xs.len()*e.ys.len()) as u32);
        let stage=if plan.whole{"gpu_full_chain"}else{"gpu_tiled_chain"};
        progress.begin_work(stage);let at=Instant::now();
        let(r,w)=render_tiles(&pipe,gpu,&mut writes,fields.as_ref(),input,output,width,height,halo,plan,edge.as_ref(),TilePhase::Full,2f64.powf(brightness),&mut tile_index,count,&mut main_fraction,submits_before,start,cancelled,progress,&mut negative,&mut exact_unavailable,None,checkpoints.as_mut().map(|cp|(&mut output_writer,Some(cp))),scan_sampler.as_mut(),allow_committed_output)?;
        bytes_read+=r;written+=w;
        progress.end_work();stages.push(StageMetrics{stage,elapsed_ms:at.elapsed().as_secs_f64()*1000.});
    }
    #[cfg(not(feature = "resource-audit"))]
    drop(phase_scope);
    // render_tiles transferred its successfully created output to this scope.
    output_guard.keep=false;
    reported_plan.estimated_bytes=reported_plan.estimated_bytes.max(prepass_peak).max(writes.peak);
    let tile_end=gpu.thread_tile_ms();
    for (i,stage) in ["in_surface","in_optics_setup","in_dir_setup"].into_iter().enumerate() {
        stages.push(StageMetrics{stage,elapsed_ms:tile_end[i]-tile_start[i]});
    }
    let transfer_end=gpu.thread_transfer_ms();
    for (i,stage) in ["in_commands","in_upload","in_readback"].into_iter().enumerate() {
        stages.push(StageMetrics{stage,elapsed_ms:transfer_end[i]-transfer_start[i]});
    }
    let io_end=TILE_IO_MS.with(|c|c.get());
    let counts = IO_COUNTS.with(|c| c.get());
    let gpu_after = spektrafilm_gpu::wgpu_backend::tile_metrics::snapshot();
    stages.push(StageMetrics { stage: "in_readback_wait",
        elapsed_ms: gpu_after.readback_wait_ms - gpu_before.readback_wait_ms });
    stages.push(StageMetrics { stage: "in_readback_copy",
        elapsed_ms: gpu_after.readback_copy_ms - gpu_before.readback_copy_ms });
    for (i,stage) in IO_STAGES.into_iter().enumerate(){
        stages.push(StageMetrics{stage,elapsed_ms:io_end[i]-io_start[i]});
    }
    let batches=gpu.thread_submits().saturating_sub(submits_before);
    if batches==0||!gpu.is_healthy(){return Err(err("GPU_EXECUTION_FAILED"));}
    progress.begin_work("output");
    let at=Instant::now();
    let mut committed_output_path = None;
    let sampler = scan_sampler.as_ref().filter(|s| s.is_complete());
    let job = checkpoint_dir.and_then(Path::parent);
    let captured = negative.and_then(|a| a.complete());
    let mut staged_scan = None;
    let mut staged_negative = None;
    if let Some(c)=checkpoints.as_mut() {
        if let Some(stream)=c.rolling.as_ref() {
            stages.push(StageMetrics{stage:"in_backup_worker",elapsed_ms:stream.worker_ms});
        }
        // Encode under the existing preview reservations. Only the calling
        // thread may poll JNI cancellation or publish files. Scope join
        // guarantees cleanup before any error/cancel escapes the export.
        let abort = std::sync::atomic::AtomicBool::new(false);
        let mut commit = || c.commit_frozen_output(output,ev,cancelled,output_writer.as_ref(),allow_committed_output);
        let (method,digest_ms,sync_ms,committed) = if rayon::current_thread_index().is_some()
            && rayon::current_num_threads() > 1 && (sampler.is_some() || captured.is_some())
        {
            rayon::in_place_scope(|scope| {
                let scan = &mut staged_scan;
                let negative = &mut staged_negative;
                let profile = &pipe.film;
                let samples = captured.as_ref();
                let stop = &abort;
                scope.spawn(move |_| {
                    let mut stopped = || stop.load(std::sync::atomic::Ordering::Acquire);
                    if let Some(s) = sampler {
                        *scan = Some(s.prepare(output, &mut stopped));
                    }
                    if let (Some(dir), Some((w,h,rgb))) = (job, samples) {
                        *negative = Some(crate::negative_preview::prepare_sampled_negative(
                            dir, profile, *w, *h, rgb, &mut stopped));
                    }
                });
                let result = commit();
                if result.is_err() { abort.store(true, std::sync::atomic::Ordering::Release); }
                result
            })
        } else {
            commit()
        }.map_err(io)?;
        committed_output_path = committed;
        stages.push(StageMetrics{stage:method,elapsed_ms:digest_ms});
        stages.push(StageMetrics{stage:"in_result_sync",elapsed_ms:sync_ms});
    }
    drop(output_writer);
    stages.push(StageMetrics{stage:"gpu_output_commit",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
    let at=Instant::now();
    // Prefer the in-memory TileSampler captured during finalized tile writes
    // (zero reads from the 600 MiB output file), falling back to disk readback
    // if extreme geometry exceeded the sampler's bounded scratch cap.
    cancel(cancelled)?;
    let preview_result = match (staged_scan, sampler) {
        (Some(result), _) => result.and_then(|p| p.map(|s| s.commit(cancelled)).transpose()),
        (None, Some(sampler)) => sampler.publish(output, cancelled),
        (None, None) => {
            let pixels_source = committed_output_path.as_deref().unwrap_or(output);
            crate::scan_preview::publish_restored_from(output, pixels_source, width, height, &params.io.output_color_space, cancelled)
        }
    };
    if let Err(e)=preview_result {if e.kind()==std::io::ErrorKind::Interrupted{return Err(io(e));}}
    stages.push(StageMetrics{stage:"gpu_scan_preview",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
    cancel(cancelled)?;progress.end_work();progress.finish_stage();
    if let Some(job_dir)=checkpoint_dir.and_then(Path::parent) {
        if let Some((preview_width,preview_height,samples))=captured {
            *late_preview=None;
            // Keep encoding inside the export permit and the capture reservation.
            // No detached worker can outlive this export's memory accounting.
            progress.begin_work("negative_preview");let at=Instant::now();
            let preview=match staged_negative {
                Some(result) => result.and_then(|p| p.commit(job_dir,cancelled)),
                None => crate::negative_preview::publish_sampled_negative(job_dir,&pipe.film,preview_width,preview_height,&samples,cancelled),
            };
            progress.end_work();
            stages.push(StageMetrics{stage:"negative_preview",elapsed_ms:at.elapsed().as_secs_f64()*1000.});
            if let Err(e)=preview {if e.kind()==std::io::ErrorKind::Interrupted{return Err(io(e));}}

        }else{
            if !matches!(exact_unavailable,"skipped_budget"|"skipped_grid") {*late_preview=None;}
            let _=crate::negative_preview::mark_current_status(job_dir,exact_unavailable,false);
        }
    }
    // No pending artifact survives a canceled/failed/quarantined GPU export.
    cancel(cancelled)?;
    if !gpu.is_healthy(){return Err(err("GPU_EXECUTION_FAILED"));}
    let at=Instant::now();
    if let Some(cache)=field_cache.as_mut() {
        let committed=cache.commit(cancelled);
        let (read,write)=cache.disk_io();bytes_read+=read;written+=write;
        cancel(cancelled)?;
        if cache_written>0 {stages.push(StageMetrics{stage:if committed{"gpu_global_fields_cache_committed"}else{"gpu_global_fields_cache_discarded"},elapsed_ms:at.elapsed().as_secs_f64()*1000.});}
    }
    if let Some(cache)=film_log_cache.as_mut(){
        let at=Instant::now();let was_hit=cache.is_hit();let committed=cache.complete(film_log_guard.as_ref().map(|guard|guard.path.as_path()),cancelled);
        let (read,write)=cache.disk_io();bytes_read+=read;written+=write;
        if let Err(error)=cancel(cancelled){cache.invalidate();return Err(error);}
        if !gpu.is_healthy(){cache.invalidate();return Err(err("GPU_EXECUTION_FAILED"));}
        stages.push(StageMetrics{stage:if committed{"gpu_film_log_cache_committed"}else if was_hit{"gpu_film_log_cache_retained"}else{"gpu_film_log_cache_not_stored"},elapsed_ms:at.elapsed().as_secs_f64()*1000.});
    }
    drop(film_log_guard);
    let mut diagnostics=crate::mobile::resident_diagnostics(gpu,batches,if !split && plan.whole{"full-resident-chain"}else{"tiled-chain"});
    let after = gpu.thread_binding_counts();
    diagnostics.write_passes = writes.passes;
    diagnostics.bind_groups = Some(std::array::from_fn(|i| after[i].saturating_sub(descriptors_before[i])));
    // Keep in lockstep with Android's optional exportCounters decoding.
    diagnostics.export_counters = Some([
        prepass_submits, prefix_submits, batches.saturating_sub(prepass_submits + prefix_submits),
        gpu_after.camera_joined - gpu_before.camera_joined,
        gpu_after.camera_budget - gpu_before.camera_budget,
        gpu_after.camera_other - gpu_before.camera_other,
        counts[0] - counts_before[0], counts[1] - counts_before[1],
        gpu_after.deferred - gpu_before.deferred, counts[2] - counts_before[2],
    ]);
    let mut metrics=metric(width,height,budget,start,setup_ms,ev,diagnostics,reported_plan,bytes_read,written,stages);
    metrics.committed_output_path = committed_output_path;
    let proof_written=film_log_cache.as_ref().map_or(0,|cache|cache.disk_io().1);
    metrics.estimated_scratch_bytes=scratch_peak.saturating_add(cache_written).saturating_add(proof_written).saturating_add(disk_scratch);metrics.peak_logical_scratch_bytes=metrics.estimated_scratch_bytes;
    if film_log_cache.is_some(){metrics.memory_policy="Conservative 272B/expanded pixel + 96MiB + retained global fields; FilmLog proof/read workspace and rollback camera fields are additionally prepaid in prefix/suffix/capture tile plans";}
    if disk_diffusion{metrics.memory_policy="Bounded disk diffusion: 192B/expanded small pixel + 96MiB fixed + 32MiB margin + capped field windows; main chain 272B/pixel with field window reservations";}
    output_guard.keep=true;
    Ok(metrics)
}

#[cfg(test)]mod tests {
 use super::*;
    #[test]
    fn writer_headroom_follows_final_plan_without_spending_the_tap_budget() {
        let mut budget=WriteBudget::new(512);
        for (side, samples) in [(1202u32,0u64),(1042,24_576),(1260,33_672)] {
            let p=u64::from(side).pow(2);
            let (base,taps)=split_write_allowance(p*16,p*12,Some(samples));
            let mut plan=TilePlan { width:1024, rows:1024, expanded_width:side, expanded_rows:side,
                estimated_bytes:FIXED_BYTES+p*BAND_BYTES_PER_PIXEL+duplicate_capture_bytes(samples), whole:false };
            let extra=budget.reserve(plan,base,true);
            assert_eq!(base+extra,(24*p).min(base+(12<<20)).min(base+budget.cap-plan.estimated_bytes));
            if side<1260 {assert_eq!(base+extra,24*p);}
            assert_eq!(base+taps,p*16);
            assert!(extra<=12<<20 && plan.estimated_bytes+extra<=budget.cap);
            assert_eq!(budget.reserve(plan,base,false),0);
            plan.estimated_bytes=budget.cap-127;
            assert_eq!(budget.reserve(plan,base,true),127);
            plan.estimated_bytes=budget.cap;
            assert_eq!(budget.reserve(plan,base,true),0);
            plan.whole=true;
            plan.estimated_bytes=256<<20;
            assert_eq!(budget.reserve(plan,base,true),0);
        }
        assert_eq!(budget.peak,budget.cap);
        assert!(prefer_positioned(true,6144,8192,1024));
        assert!(!prefer_positioned(false,6144,8192,1024));
        assert!(!prefer_positioned(true,6144,8192,683));
        assert!(!prefer_positioned(true,1024,1024,1024));
    }

    #[test]
    fn writer_backpressure_checks_cancellation_outside_queue_lock() {
        let q=WriteQueue::new();
        let tile=||PackedCore{rgb:spektrafilm_gpu::ExportRgb {
            width:2,height:1,data:vec![0.;6]},x:0,y:0};
        q.push(tile(),48,&mut ||false).unwrap();
        q.push(tile(),48,&mut ||false).unwrap();
        let guard=WriteQueueAbortGuard{queue:Some(&q)};
        let error=q.push(tile(),48,&mut ||{
            assert_eq!(q.state.try_lock().unwrap().peak_bytes,48);
            true
        }).unwrap_err();
        assert_eq!(error.code,"CANCELLED");
        drop(guard);
        assert!(q.state.lock().unwrap().queue.is_empty());
    }

    #[cfg(all(unix, target_endian="little",not(feature="resource-audit")))]
    #[test]
    fn positioned_and_eligible_mapped_output_match_on_clipped_rows() {
        let dir=std::env::temp_dir().join(format!("spool-modes-{}",std::process::id()));
        fs::create_dir(&dir).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup {fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
        let _cleanup=Cleanup(dir.clone());
        let (w,h)=(2049u32,719u32);
        for positioned in [false,true] {
            let path=dir.join(if positioned {"positioned"}else{"eligible"});
            let mut out=ExportOutputWriter::open(&path,w,h,true,positioned).unwrap();
            if positioned { assert!(!out.is_mapped()); }
            eprintln!("positioned={positioned} mapped={}",out.is_mapped());
            for x in (0..w).step_by(1024) {
                let width=(w-x).min(1024);
                let data=(0..width*h*3).map(|i|((i+7*x)%10007) as f32/373.).collect();
                let tile=PackedCore{rgb:spektrafilm_gpu::ExportRgb{width,height:h,data},x,y:0};
                tile.write(&mut out,w,0.875,None,None,None).unwrap();
            }
            out.into_file().unwrap().sync_all().unwrap();
        }
        let mut a=File::open(dir.join("eligible")).unwrap();
        let mut b=File::open(dir.join("positioned")).unwrap();
        let mut x=vec![0;w as usize*12];let mut y=x.clone();
        for _ in 0..h {
            a.read_exact(&mut x).unwrap();
            b.read_exact(&mut y).unwrap();
            assert_eq!(x,y);
        }
    }

    #[test]
    fn slow_writer_and_deferred_taps_share_one_donor_slot() {
        // 2048 x 2860 with a 118 px halo and a 256 px negative preview.
        let pixels = 1260 * 1260;
        let donor = pixels * DONOR_SLOT_BYTES_PER_PIXEL;
        let plane = pixels * 12;
        let core = 1024 * 1024 * 12;
        let (writer, taps) = split_write_allowance(donor, plane, Some(33_672));
        assert_eq!(taps, 2_694_016);
        assert_eq!(writer + taps, donor);
        assert!(writer >= plane && writer < 2 * core);
        assert!(duplicate_capture_bytes(33_673) > taps);
        assert_eq!(split_write_allowance(donor, plane, Some(0)), (donor, 0));
        for peak in [None, Some(u64::MAX)] {
            let (writer, taps) = split_write_allowance(donor, plane, peak);
            assert_eq!((writer, taps), (plane, donor - plane));
            assert!(duplicate_capture_bytes(u64::MAX) > taps);
        }
    }

    #[test]
    fn rolling_writer_drains_coalesced_bands_and_a_partial_final_page() {
        use std::sync::atomic::Ordering;
        let root = std::env::temp_dir().join(format!("spool-watermark-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
        }
        let _cleanup = Cleanup(root.clone());
        let (w, h) = (1025u32, 1413u32);
        let data = root.join("data");
        fs::create_dir(&data).unwrap();
        let input = root.join("input");
        let source = root.join("final.rgb");
        let dir = root.join("checkpoint");
        let stride = w as usize * 12;
        let total = u64::from(h) * stride as u64;
        File::create_new(&input).unwrap().set_len(total).unwrap();
        let id = Identity::new(&data, &input, w, h, "spool".into(), &mut || false).unwrap();
        let mut cp = Checkpoints::open(&dir, id.clone(), &mut || false).unwrap();
        let mut out = ExportOutputWriter::create(&source, w, h, true).unwrap();
        let mut stream = cp.prepare_output(&source, true).unwrap();
        let queue = WriteQueue::new();
        queue.state.lock().unwrap().hashing = true;
        let row: Vec<_> = (0..stride).map(|i| (i % 251) as u8).collect();
        std::thread::scope(|scope| {
            scope.spawn(|| queue.hash_rows(&mut stream, w));
            let mut guard = WriteQueueAbortGuard { queue: Some(&queue) };
            for y in 0..h {
                out.write_at(&row, u64::from(y) * stride as u64).unwrap();
                out.retire_rows(y + 1, w);
                let _state = queue.state.lock().unwrap();
                queue.completed_rows.store(y + 1, Ordering::Release);
                // Do not explicitly wake for the last band. finish must
                // drain the entire prefix, even when the consumer is behind.
                if y % 500 == 0 { queue.cv.notify_all(); }
            }
            queue.finish(&mut || false).unwrap();
            guard.queue = None;
        });
        assert!(!stream.pending(total));
        cp.rolling = Some(stream);
        let writer = out.into_file().unwrap();
        cp.commit_frozen_output(&source, None, &mut || false, Some(&writer), true).unwrap();
        let reopened = Checkpoints::open(&dir, id, &mut || false).unwrap();
        assert_eq!(reopened.stage(), 6);
        let restored = fs::read(reopened.stage6_plane_path().unwrap()).unwrap();
        assert_eq!(restored.len() as u64, total);
        assert!(restored.chunks_exact(stride).all(|r| r == row));
    }

    #[test]
    fn outstanding_checkpoint_accepts_cancellation_while_waiting() {
        let queue = WriteQueue::new();
        queue.state.lock().unwrap().hashing = true;
        let guard = WriteQueueAbortGuard { queue: Some(&queue) };
        assert_eq!(queue.finish(&mut || true).unwrap_err().code, "CANCELLED");
        drop(guard);
        assert!(queue.state.lock().unwrap().aborted);
    }

    #[test]
    fn overlapping_gamut_matches_serial_output_and_cancels_before_publication() {
        let Some(gpu) = crate::mobile::full_chain_gpu() else {
            assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(), Ok("1"));
            return;
        };
        let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let load = |name| spektrafilm_core::profile::load_profile_by_name(&data, name).unwrap();
        let mut params = RuntimeParams::default();
        params.camera.auto_exposure = false;
        params.gpu_render_mode = GpuRenderMode::Optimized;
        params.camera.diffusion_filter.active = false;
        params.enlarger.diffusion_filter.active = false;
        params.scanner.unsharp_mask = [0., 0.];
        params.scanner.lens_blur = 0.;
        params.film_render.grain.active = false;
        params.film_render.dir_couplers.active = true;
        params.io.output_gamut_compress.algorithm = "cam16ucs".into();
        let pipe = Pipeline::new_with_spectral(
            load("kodak_portra_400"), load("kodak_portra_endura"), params, &data,
        ).unwrap();
        assert!(pipe.can_defer_gpu_gamut());
        let dir = std::env::temp_dir().join(format!("filmroom-overlap-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
        }
        let _cleanup = Cleanup(dir.clone());
        let (w, h) = (445, 363);
        let input = dir.join("exposures.f32");
        fs::write(&input, (0..w*h*3).flat_map(|i| {
            ((i * 89 % 401) as f32 / 100. - 2.).to_le_bytes()
        }).collect::<Vec<_>>()).unwrap();
        // Six tiles including a one-column edge. The first two expanded
        // tiles exceed 256² pixels, so the second has a DIR checkpoint
        // while completing the first tile's deferred gamut conversion.
        let plan = TilePlan { width: 222, rows: 200, expanded_width: 368, expanded_rows: 346,
            estimated_bytes: FIXED_BYTES + 368 * 346 * BAND_BYTES_PER_PIXEL, whole: false };
        let run = |workers, output: &Path, interrupt| {
            rayon::ThreadPoolBuilder::new().num_threads(workers).build().unwrap().install(|| {
                let stop = std::cell::Cell::new(false);
                let mut progress = crate::streamed_progress::Reporter::new(|e| {
                    if interrupt && e.gpu.is_some_and(|g| g.tile_index == 2 && g.phase == Some("dir")) {
                        stop.set(true);
                    }
                });
                render_tiles(&pipe, gpu, &mut WriteBudget::new(512), None, &input, output, w, h, 73, plan, None,
                    TilePhase::FromFilmLog, 1., &mut 0, tile_count(w, h, plan), &mut 0,
                    gpu.thread_submits(), Instant::now(), &mut || stop.get(), &mut progress,
                    &mut None, &mut "not_applicable", None, None, None, false)
            })
        };
        let serial = dir.join("serial.rgb");
        let parallel = dir.join("overlap.rgb");
        let cancelled = dir.join("cancelled.rgb");
        assert_eq!(run(1, &serial, false).unwrap(), run(3, &parallel, false).unwrap());
        assert_eq!(fs::read(serial).unwrap(), fs::read(parallel).unwrap());
        assert_eq!(run(3, &cancelled, true).unwrap_err().code, "CANCELLED");
        assert!(!cancelled.exists());
    }

 #[test]
 fn packed_core_keeps_stride_and_exposure_and_rejects_overflow() {
    let path=std::env::temp_dir().join(format!("gpu-pack-check-{}",std::process::id()));
    let mut out=ExportOutputWriter::create(&path, 6, 5, true).unwrap();
    let tile=|| PackedCore {x:2,y:1,rgb:spektrafilm_gpu::ExportRgb {
        width:3,height:3,data:(0..27).map(|k| k as f32/3.).collect()}};
    let gain=2.0f64.powf(0.35);
    assert_eq!(tile().write(&mut out,6,gain,None,None,None).unwrap(),3*3*12);
    let bytes=fs::read(&path).unwrap();
    for y in 0..5 {for x in 0..6 {for c in 0..3 {
        let i=((y*6+x)*3+c)*4;
        let v=f32::from_le_bytes(bytes[i..i+4].try_into().unwrap());
        let expected=if (1..4).contains(&y) && (2..5).contains(&x) {
            (((((y-1)*3+(x-2))*3+c) as f32/3.) as f64*gain) as f32
        } else {0.};
        assert_eq!(v,expected);
    }}}
    assert_eq!(tile().write(&mut out,6,f64::MAX,None,None,None).unwrap_err().code,"NONFINITE_OUTPUT");
    assert_eq!(fs::read(&path).unwrap(),bytes);
    fs::remove_file(path).unwrap();
 }

 #[test]
 fn old_gpu_checkpoints_restore_only_matching_completed_exports() {
    let root=std::env::temp_dir().join(format!("gpu-checkpoint-upgrade-{}",std::process::id()));
    fs::create_dir(&root).unwrap();
    struct Cleanup(PathBuf);
    impl Drop for Cleanup {fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
    let _cleanup=Cleanup(root.clone());
    let data=root.join("data");
    fs::create_dir(&data).unwrap();
    let input=root.join("input");
    let pixels=[0.25f32.to_le_bytes();3].concat();
    fs::write(&input,&pixels).unwrap();
    let film="kodak_portra_400";
    let paper="kodak_portra_endura";
    let mut params=RuntimeParams::default();
    params.gpu_render_mode=GpuRenderMode::Optimized;
    let identity=|algorithm,params:&RuntimeParams,brightness|{
        let config=checkpoint_configuration(algorithm,film,paper,params,brightness).unwrap();
        Identity::new(&data,&input,1,1,config,&mut ||false).unwrap()
    };
    let mut tail=params.clone();
    tail.film_render.dir_couplers.active=true;
    tail.film_render.dir_couplers.diffusion_size_um=0.;
    tail.film_render.dir_couplers.diffusion_tail_weight=0.06;
    tail.film_render.dir_couplers.diffusion_tail_um=200.;
    let stale=root.join("stale-tail");
    fs::create_dir(&stale).unwrap();
    let mut prior=Checkpoints::open(&stale.join(V9_DIR),identity(V9_ALGORITHM,&tail,0.),&mut ||false).unwrap();
    prior.commit(6,std::slice::from_ref(&input),None,&mut ||false).unwrap();
    let (fresh,version)=open_gpu_checkpoint(&stale,identity(ALGORITHM,&tail,0.),film,paper,&tail,0.,&mut ||false).unwrap();
    assert_eq!((fresh.stage(),version),(0,ALGORITHM));
    for (index,(algorithm,mode)) in [
        (LEGACY_GPU_ALGORITHM,GpuRenderMode::Reference),
        (LEGACY_GPU_ALGORITHM,GpuRenderMode::Optimized),
        (LEGACY_GPU_ALGORITHM,GpuRenderMode::Fast),
        (LEGACY_MULTISCALE_ALGORITHM,GpuRenderMode::Optimized),
        (PREVIOUS_GPU_ALGORITHM,GpuRenderMode::Optimized),
        (V9_ALGORITHM,GpuRenderMode::Optimized),
    ].into_iter().enumerate() {
        let job=root.join(format!("job-{index}"));
        fs::create_dir(&job).unwrap();
        let legacy=job.join(if algorithm==PREVIOUS_GPU_ALGORITHM {
            PREVIOUS_GPU_CHECKPOINT_DIR
        } else if algorithm==V9_ALGORITHM {V9_DIR} else { LEGACY_GPU_CHECKPOINT_DIR });
        let mut previous=params.clone();
        previous.gpu_render_mode=mode;
        let mut checkpoint=Checkpoints::open(&legacy,identity(algorithm,&previous,0.),&mut ||false).unwrap();
        checkpoint.commit(6,std::slice::from_ref(&input),None,&mut ||false).unwrap();

        let (checkpoint,restored_version)=open_gpu_checkpoint(
            &job,identity(ALGORITHM,&params,0.),film,paper,&params,0.,&mut ||false).unwrap();
        assert_eq!(checkpoint.stage(),6);
        assert_eq!(restored_version,algorithm);
        assert!(!job.join(GPU_CHECKPOINT_DIR).exists());
        let output=job.join("output");
        restore_output(&checkpoint,&output,&mut ||false).unwrap();
        assert_eq!(fs::read(output).unwrap(),pixels);

        let (checkpoint,fresh_version)=open_gpu_checkpoint(
            &job,identity(ALGORITHM,&params,0.5),film,paper,&params,0.5,&mut ||false).unwrap();
        assert_eq!(checkpoint.stage(),0);
        assert_eq!(fresh_version,ALGORITHM);
        assert!(job.join(GPU_CHECKPOINT_DIR).is_dir());
        assert!(legacy.join("manifest.json").is_file());
    }
 }

 #[test]
 fn multiscale_dir_fits_the_reference_suffix_budget() {
    let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let mobile=crate::mobile::MobileParams::default();
    let film=spektrafilm_core::profile::load_profile_by_name(&data,&mobile.film_stock).unwrap();
    let paper=spektrafilm_core::profile::load_profile_by_name(&data,&mobile.paper_stock).unwrap();
    let params=mobile.runtime_for_film(&film);
    let (width,height)=(3072,4096);
    let pitch=35000./height as f32;
    let optimized=Pipeline::new(film,paper,params.clone());
    let mut reference_params=params;
    reference_params.gpu_render_mode=GpuRenderMode::Reference;
    let optimized_halo=optimized.gpu_split_halo_pixels(pitch).1;
    let reference_halo=optimized.with_params(reference_params).gpu_split_halo_pixels(pitch).1;
    assert_eq!(optimized_halo,reference_halo);
    for (budget,expected_tiles) in [(140,95_488),(150,4_028)] {
        let plan=tile_plan(width,height,optimized_halo,budget,128*1024*1024,0).unwrap();
        assert_eq!(tile_count(width,height,plan),expected_tiles);
    }
 }

 #[test]
 fn portra_negative_fits_18_tiles_in_both_orientations() {
    // 35 mm Portra 400, scatter on, halation off, scanner glare 0.8%.
    let (budget, binding, halo) = (512, 128 * 1024 * 1024, 210);
    for (w,h) in [(4096,3072), (3072,4096)] {
        let base = tile_plan(w,h,halo,budget,binding,0).unwrap();
        assert_eq!(tile_count(w,h,base),18);
        let capture = crate::negative_preview::GpuDensityAssembly::new(w,h).unwrap();
        let reserve = capture.peak_reservation(base.width,base.rows).unwrap();
        let plan = tile_plan(w,h,halo,budget,binding,reserve).unwrap();
        assert!(optional_plan_admitted(w,h,halo,base,plan));
        assert_eq!(tile_count(w,h,plan),18);
        assert_eq!((plan.width,plan.rows),if w>h {(683,1024)} else {(1024,683)});
        assert!(capture.peak_reservation(plan.width,plan.rows).unwrap() <= reserve);
        assert!(plan.estimated_bytes<=512*1024*1024);
        let capture = capture.upgrade_for_plans(
            &[(plan.width,plan.rows,plan.estimated_bytes)],512*1024*1024).unwrap();
        assert_eq!(capture.edge(),256);
    }
    // Black Pro-Mist retains a 683x512 RGB field in the main pass.
    let retained = 683*512*36+152;
    let base = tile_plan(4096,3072,halo,budget,binding,retained).unwrap();
    let capture = crate::negative_preview::GpuDensityAssembly::new(4096,3072).unwrap();
    let reserve = capture.peak_reservation(base.width,base.rows).unwrap();
    let plan = tile_plan(4096,3072,halo,budget,binding,retained+reserve).unwrap();
    assert!(capture.peak_reservation(plan.width,plan.rows).unwrap() <= reserve);
    assert!(optional_plan_admitted(4096,3072,halo,base,plan));
    assert_eq!(tile_count(4096,3072,plan),20);
 }
 #[test]
 #[ignore="Two full 12 MP renders on a serial Vulkan device and 600 MiB of scratch space"]
 fn portra_negative_does_not_change_export_pixels() {
    let (w,h)=(4096u32,3072u32);
    let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let root=std::env::temp_dir().join(format!("gpu-negative-portra-{}",std::process::id()));
    fs::create_dir(&root).unwrap();
    struct Cleanup(PathBuf);
    impl Drop for Cleanup {fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
    let _cleanup=Cleanup(root.clone());
    let attempt="12345678-1234-1234-1234-123456789abc";
    fs::write(root.join("scan-preview-attempt"),attempt).unwrap();
    let input=root.join("input.rgb");
    let mut source=File::create(&input).unwrap();
    for y in 0..h {
        let row:Vec<u8>=(0..w*3).flat_map(|i|(0.01f32+((i*13+y*17)%251)as f32/180.).to_le_bytes()).collect();
        source.write_all(&row).unwrap();
    }
    drop(source);
    let mut m=crate::mobile::MobileParams::default();
    m.mode="export".into();m.memory_budget_mi_b=512;m.halation_amount=0.;m.scatter_amount=1.;
    m.scan_glare_percent=0.8;m.scan_glare_blur=2.;
    let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();
    let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
    let params=m.runtime_for_film(&film);
    let run=|name:&str,checkpoint:Option<&Path>|{
        let output=root.join(name);
        let mut tiles=0;
        let mut reporter=crate::streamed_progress::Reporter::new(|event| {
            if let Some(gpu)=event.gpu {
                if gpu.tile_phase==Some("full") { tiles=tiles.max(gpu.tile_index); }
            }
        });
        let metrics=export(None,&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,
            checkpoint,false,w,h,512,0.,&mut||false,&mut reporter,&mut None).unwrap();
        assert!(metrics.gpu.active && metrics.gpu.cpu_fallbacks==0);
        assert!(metrics.spatial_peak_explicit_buffer_bytes<=512*1024*1024);
        let tile=metrics.gpu_tiles.unwrap();
        let geometry=(tile.core_width,tile.core_height,tiles);
        assert_eq!(fs::metadata(&output).unwrap().len(),u64::from(w)*u64::from(h)*12);
        (File::open(output).unwrap(),metrics.gpu.gpu_batches,geometry)
    };
    let (mut captured,submits,captured_grid)=run("with.rgb",Some(&root.join("checkpoint")));
    assert_eq!(fs::read_to_string(root.join(format!("negative-preview-{attempt}.status"))).unwrap(),"ready");
    let png=fs::read(root.join(format!("negative-preview-{attempt}.png"))).unwrap();
    assert_eq!(&png[..8],b"\x89PNG\r\n\x1a\n");
    assert_eq!(&png[16..20],&256u32.to_be_bytes());
    assert_eq!(&png[20..24],&192u32.to_be_bytes());
    let (mut plain,plain_submits,plain_grid)=run("without.rgb",None);
    assert_eq!(submits,plain_submits);
    let mut a=vec![0u8;w as usize*12];let mut b=a.clone();
    for row in 0..h {
        captured.read_exact(&mut a).unwrap();plain.read_exact(&mut b).unwrap();
        assert!(a==b,"Negative capture changed output row {row}");
    }
    // The uniform planner uses 6 x 3 cores. The export balances the short
    // edges into 4 x 4, with a maximum core of 1024 x 873 on this fixture.
    assert_eq!(captured_grid,plain_grid);
    assert_eq!(captured_grid,(1024,873,16));
 }
 #[test]
 fn optional_reservations_never_amplify_authoritative_work() {
  for (w,h,halo) in [(2000,3000,297),(3072,4096,405),(4000,6000,591),(6000,8000,787)] {
   let base=tile_plan(w,h,halo,512,128*1024*1024,13_500_136+70_896);
   for extra in [0,4_188_144,18_742_880] {
    let candidate=tile_plan(w,h,halo,512,128*1024*1024,13_500_136+70_896+extra);
    if let (Ok(a),Ok(b))=(&base,&candidate) {
     let admitted=optional_plan_admitted(w,h,halo,*a,*b);
     let a=tile_cost(w,h,halo,a.width,a.rows);let b=tile_cost(w,h,halo,b.width,b.rows);
     assert_eq!(admitted,b.expanded_pixels<=a.expanded_pixels&&b.row_io<=a.row_io&&b.tiles<=a.tiles);
     if w==4000&&extra>0 {assert!(!admitted,"24 MP optional reservation must not multiply overlap");}
    }
   }
  }
 }
 #[test]
 fn restore_collision_and_cancel_never_delete_foreign_output() {
  let root=std::env::temp_dir().join(format!("gpu-restore-test-{}",std::process::id()));fs::create_dir(&root).unwrap();
  struct Cleanup(PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}let _cleanup=Cleanup(root.clone());
  let data=root.join("data");fs::create_dir(&data).unwrap();
  let input=root.join("input");fs::write(&input,[0u8;12]).unwrap();
  let identity=crate::checkpoint::Identity::new(&data,&input,1,1,"test".into(),&mut||false).unwrap();
  let mut checkpoint=crate::checkpoint::Checkpoints::open(&root.join("checkpoint"),identity,&mut||false).unwrap();
  checkpoint.commit(6,&[input],None,&mut||false).unwrap();
  let output=root.join("output");fs::write(&output,b"foreign").unwrap();
  assert!(restore_output(&checkpoint,&output,&mut||false).is_err());assert_eq!(fs::read(&output).unwrap(),b"foreign");
  fs::remove_file(&output).unwrap();
  let mut calls=0;
  assert_eq!(restore_output(&checkpoint,&output,&mut||{calls+=1;calls>=2}).unwrap_err().code,"CANCELLED");
  assert!(!output.exists());
  assert!(!fs::read_dir(&root).unwrap().any(|e|e.unwrap().file_name().to_string_lossy().starts_with(".gpu-restore-")));
  restore_output(&checkpoint,&output,&mut||false).unwrap();assert_eq!(fs::read(&output).unwrap(),[0u8;12]);
  fs::remove_file(&output).unwrap();
  // Refuse a changed checkpoint even if it had passed validation on open.
  fs::write(root.join("checkpoint/stage-6/0.bin"), [1u8;12]).unwrap();
  assert!(restore_output(&checkpoint,&output,&mut||false).is_err());
  assert!(!output.exists());
 }
 #[test]
 fn cinestill_non_split_tiled_prepass_reserves_physical_kernels() {
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
  let mut m=crate::mobile::MobileParams::default();m.film_stock="cinestill_800t".into();m.paper_stock="kodak_2383".into();
  m.grain_amount=0.;m.scatter_amount=0.;m.dir_amount=0.;m.film_format_mm=35.;
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();
  let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
  let pipe=Pipeline::new_with_spectral(film.clone(),paper,m.runtime_for_film(&film),&data).unwrap();
  let(w,h,budget,binding)=(768,512,128,128*1024*1024);
  let halo=pipe.banded_halo_pixels(35000./w as f32);
  let construction=pipe.gpu_diffusion_working_bytes(w,h).unwrap();
  let kernels=pipe.gpu_halation_working_bytes(w,h).unwrap();assert!(kernels>0);
  let prepass=tile_plan(w,h,halo,budget,binding,construction).unwrap();
  assert!(!prepass.whole);assert!(!split_is_worthwhile(w,h,halo,prepass));
  assert!(pipe.params.film_render.halation.headroom_active(),"headroom makes the non-split prepass reachable");
  let fields=spektrafilm_core::pipeline::DiffusionScatteredFields{highlight_max_raw:Some(1.),..Default::default()};
  let retained=fields.retained_working_bytes().unwrap();
  let reserve=full_field_reservation(Some(retained),construction,0,kernels).unwrap();
  assert_eq!(reserve,retained+kernels);
  let main=tile_plan(w,h,halo,budget,binding,reserve).unwrap();
  assert_eq!(main.estimated_bytes,FIXED_BYTES+reserve+u64::from(main.expanded_width)*u64::from(main.expanded_rows)*BAND_BYTES_PER_PIXEL);
  assert!(main.estimated_bytes<=u64::from(budget)*1024*1024);
 }

 #[test]
 fn cinestill_fields_some_none_and_split_full_reserve_kernels_once() {
  for kernels in [0,17] {for external in [false,true] {
   let retained=external.then_some(100);let suffix_retained=if external{20}else{0};
   let construction=400+kernels;let early=10;
   assert_eq!(full_field_reservation(retained,construction,early,kernels),
    Some(if external{110+kernels}else{410+kernels}),"full external={external} kernels={kernels}");
   assert_eq!(split_field_reservations(retained.unwrap_or(0),suffix_retained,early,kernels),
    Some((retained.unwrap_or(0)+early+kernels,suffix_retained+early)),
    "split external={external} kernels={kernels}");
  }}
  assert_eq!(full_field_reservation(Some(u64::MAX),0,0,1),None);
  assert_eq!(full_field_reservation(None,u64::MAX,1,17),None);
  assert_eq!(full_field_reservation(None,17,0,17),Some(17),"None construction already owns kernels");
 }

 #[test]
 fn cinestill_split_prefix_prepays_kernels_without_charging_suffix() {
  let kernels=spektrafilm_gpu::back_reflection_working_bytes(120.,1.,1.,5.).unwrap();
  assert!(kernels>0);
  assert_eq!(split_field_reservations(100,20,10,kernels),Some((110+kernels,30)));
  assert_eq!(split_field_reservations(100,20,10,0),Some((110,30)));
  assert_eq!(split_field_reservations(u64::MAX,20,10,kernels),None);
 }

 thread_local!{pub(super) static FILMLOG_TEST_CORE_ROWS:std::cell::Cell<Option<u32>>=const{std::cell::Cell::new(None)};}
 #[cfg(unix)]
 #[test]
 #[ignore="Actual GPU FilmLog cross-export, suffix-change, corruption and cancellation oracle; explicit serial GPU window required"]
 fn film_log_cross_export_real_gpu(){
  let gpu=crate::mobile::full_chain_gpu().expect("Configured actual GPU required");assert!(gpu.is_healthy());
  struct ResetGeometry;impl Drop for ResetGeometry{fn drop(&mut self){FILMLOG_TEST_CORE_ROWS.set(None);}}
  FILMLOG_TEST_CORE_ROWS.set(Some(36));let _reset_geometry=ResetGeometry;
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data").canonicalize().unwrap();
  let root=std::env::temp_dir().join(format!("gpu-filmlog-reuse-{}",std::process::id()));fs::create_dir(&root).unwrap();
  struct Cleanup(PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}let _cleanup=Cleanup(root.clone());
  fs::create_dir(root.join("files")).unwrap();fs::create_dir(root.join("cache")).unwrap();let local_data=root.join("files/data");std::os::unix::fs::symlink(data,&local_data).unwrap();
  let(w,h)=(65u32,71u32);let source=(0..w*h*3).flat_map(|i|(0.01f32+(i%251)as f32/300.).to_le_bytes()).collect::<Vec<_>>();
  let mut attempt=0;
  for(route,film_name,paper_name)in[("print","kodak_portra_400","kodak_portra_endura"),("print","kodak_trix","kodak_2302"),("direct","kodak_portra_400","kodak_portra_endura")]{
   let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.output_route=route.into();m.film_stock=film_name.into();m.paper_stock=paper_name.into();m.diffusion_filter="black_pro_mist".into();m.print_diffusion_filter="glimmerglass".into();m.auto_exposure=true;m.highlight_boost_ev=0.25;
   let film=spektrafilm_core::profile::load_profile_by_name(&local_data,film_name).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&local_data,paper_name).unwrap();let base=m.runtime_for_film(&film);
   let mut run=|params:&RuntimeParams,brightness:f64,cache:bool,cancel_on_gpu:bool,corrupt_after_first_tile:bool|{
    attempt+=1;let job=root.join(format!("job-{attempt}"));fs::create_dir(&job).unwrap();let input=job.join("input.rgb");let output=job.join("output.rgb");fs::write(&input,&source).unwrap();
    let cancel_now=std::cell::Cell::new(false);let corrupted=std::cell::Cell::new(false);
    let mut reporter=crate::streamed_progress::Reporter::new(|p|{
        if cancel_on_gpu&&p.gpu.is_some_and(|g|g.completed_submits>0){cancel_now.set(true);}
        if corrupt_after_first_tile&&p.pass_updated&&!corrupted.replace(true){
            // This callback is after the first suffix core was written. Its GPU
            // call completed and fenced before the next cached read can fail.
            assert!(output.metadata().unwrap().len()>0);
            let mut file=OpenOptions::new().write(true).open(root.join("cache/film-export-filmlog-reuse-v1/image.bin")).unwrap();
            file.seek(SeekFrom::Start((u64::from(w)*u64::from(h)-1)*12)).unwrap();file.write_all(&f32::NAN.to_le_bytes()).unwrap();file.sync_all().unwrap();
        }
    });
    let cp=job.join("checkpoint");
    let checkpoint=(!params.io.preserve_output_highlights).then_some(cp.as_path());
    let result=crate::export_reuse::with_disk_reserve(cache.then_some(64*1024*1024),||export_with_split(params,film_name,paper_name,&film,&paper,&local_data,&input,&output,checkpoint,w,h,128,brightness,&mut||cancel_now.get(),&mut reporter,Some(true)));
    match result{Ok(metrics)=>{assert!(metrics.gpu.active&&metrics.gpu.gpu_batches>0);assert!(metrics.spatial_peak_explicit_buffer_bytes<=128*1024*1024);let bytes=fs::read(&output).unwrap();assert_eq!(bytes.len(),w as usize*h as usize*12);fs::remove_dir_all(&job).unwrap();Ok((bytes,metrics))},Err(error)=>{assert!(!output.exists(),"Failed attempt must remove its partial output");fs::remove_dir_all(&job).unwrap();Err(error)}}
   };
   let has=|metrics:&StreamedMetrics,name:&str|metrics.stages.iter().any(|s|s.stage==name);
   let(cold,cold_metrics)=run(&base,0.,true,false,false).unwrap();assert!(has(&cold_metrics,"gpu_film_log_cache_committed"));
   let(hit,hit_metrics)=run(&base,0.,true,false,false).unwrap();assert!(has(&hit_metrics,"gpu_film_log_cache_hit"));assert!(!has(&hit_metrics,"gpu_film_log"));assert_eq!(cold,hit);
   let mut hdr=base.clone();hdr.io.preserve_output_highlights=true;
   let(extended,metrics)=run(&hdr,0.,true,false,false).unwrap();
   assert!(has(&metrics,"gpu_global_fields_cache_hit") && has(&metrics,"gpu_film_log_cache_hit"));
   let(independent,_)=run(&hdr,0.,false,false,false).unwrap();
   assert_eq!(extended,independent,"Independent preserve-highlights render");
   hdr.camera.exposure_compensation_ev+=0.25;
   let(_,metrics)=run(&hdr,0.,true,false,false).unwrap();
   assert!(!has(&metrics,"gpu_global_fields_cache_hit") && !has(&metrics,"gpu_film_log_cache_hit"));
   let(bright,bright_metrics)=run(&base,1.,true,false,false).unwrap();assert!(has(&bright_metrics,"gpu_film_log_cache_hit"));let(oracle,_)=run(&base,1.,false,false,false).unwrap();assert_eq!(bright,oracle,"Original uncached split route is the brightness oracle");
   let mut suffix=base.clone();suffix.scanner.unsharp_mask=[0.5,0.6];
   let(changed,changed_metrics)=run(&suffix,0.,true,false,false).unwrap();assert!(has(&changed_metrics,"gpu_film_log_cache_hit"),"Scanner-only change must reuse FilmLog while using fresh suffix state");let(oracle,_)=run(&suffix,0.,false,false,false).unwrap();assert_eq!(changed,oracle);
   if route=="direct" { assert!(has(&changed_metrics,"gpu_global_fields_cache_hit")); }
   let image=root.join("cache/film-export-filmlog-reuse-v1/image.bin");
   let(replayed,replayed_metrics)=run(&suffix,0.,true,false,true).unwrap();assert!(has(&replayed_metrics,"gpu_film_log_cache_corrupt_replayed"));assert_eq!(replayed,oracle,"Corruption must replay cold, never mix cached and cold output");
   let mut upstream=suffix.clone();upstream.camera.exposure_compensation_ev+=0.25;
   let(changed,upstream_metrics)=run(&upstream,0.,true,false,false).unwrap();assert!(!has(&upstream_metrics,"gpu_film_log_cache_hit"));let(oracle,_)=run(&upstream,0.,false,false,false).unwrap();assert_eq!(changed,oracle);
   let error=run(&upstream,0.,true,true,false).unwrap_err();assert_eq!(error.code,"CANCELLED");assert!(!image.exists(),"Cancelled/failed active lease must not survive as a reusable entry");assert!(gpu.is_healthy());
   eprintln!("FILMLOG_CROSS_EXPORT route={route} film={film_name} coldSubmits={} hitSubmits={} coldMs={} hitMs={}",cold_metrics.gpu.gpu_batches,hit_metrics.gpu.gpu_batches,cold_metrics.elapsed_ms,hit_metrics.elapsed_ms);
  }
 }

 #[test]fn film_log_key_covers_actual_fields_backend_ae_pitch_and_geometry(){
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");let m=crate::mobile::MobileParams::default();
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
  let pipe=Pipeline::new_with_spectral(film.clone(),paper,m.runtime_for_film(&film),&data).unwrap();
  let plan=TilePlan{width:32,rows:27,expanded_width:64,expanded_rows:64,estimated_bytes:0,whole:false};
  let fields=spektrafilm_core::pipeline::DiffusionScatteredFields{highlight_max_raw:Some(1.),camera:Some(spektrafilm_core::pipeline::DiffusionScattered{disk:None,crop:None,field:vec![0.,1.,2.],small_w:1,small_h:1,d:4,p_s:0.25}),enlarger:None};
  let key=|fields:Option<&spektrafilm_core::pipeline::DiffusionScatteredFields>,ev,pitch,backend,adapter,prefix,prepass,halo|film_log_configuration(&pipe,fields,ev,pitch,backend,adapter,prefix,prepass,halo,&mut||false).unwrap();
  let original=key(Some(&fields),Some(0.25),4.25,1,"gpu",plan,plan,4);
  for changed in[key(None,Some(0.25),4.25,1,"gpu",plan,plan,4),key(Some(&fields),Some(0.5),4.25,1,"gpu",plan,plan,4),key(Some(&fields),Some(0.25),4.5,1,"gpu",plan,plan,4),key(Some(&fields),Some(0.25),4.25,2,"gpu",plan,plan,4),key(Some(&fields),Some(0.25),4.25,1,"other",plan,plan,4),key(Some(&fields),Some(0.25),4.25,1,"gpu",TilePlan{rows:28,..plan},plan,4),key(Some(&fields),Some(0.25),4.25,1,"gpu",plan,TilePlan{rows:28,..plan},4),key(Some(&fields),Some(0.25),4.25,1,"gpu",plan,plan,5)]{assert_ne!(original,changed);}
  let mut changed=fields.clone();changed.highlight_max_raw=Some(2.);assert_ne!(original,key(Some(&changed),Some(0.25),4.25,1,"gpu",plan,plan,4));
  let mut changed=fields.clone();changed.camera.as_mut().unwrap().field[0]=-0.;assert_ne!(original,key(Some(&changed),Some(0.25),4.25,1,"gpu",plan,plan,4));
  let mut changed=fields.clone();changed.enlarger=changed.camera.clone();assert_eq!(original,key(Some(&changed),Some(0.25),4.25,1,"gpu",plan,plan,4),"Fresh downstream enlarger field is not a FilmLog dependency");
 }

 #[test]fn global_fields_key_covers_science_rng_backend_ae_and_reduction_geometry(){
  let p=RuntimeParams::default();let plan=TilePlan{width:32,rows:27,expanded_width:64,expanded_rows:64,estimated_bytes:0,whole:false};
  let key=|p:&RuntimeParams|global_fields_configuration(p,"film","paper",Some(0.25),4.25,123,"adapter",plan,plan).unwrap();let original=key(&p);
  let changes:Vec<Box<dyn Fn(&mut RuntimeParams)>>=vec![
   Box::new(|p|p.camera.exposure_compensation_ev+=0.1),Box::new(|p|p.camera.auto_exposure_method="median".into()),
   Box::new(|p|p.camera.pixel_size_um_override=Some(4.25)),Box::new(|p|p.camera.diffusion_filter.strength+=0.1),
   Box::new(|p|p.enlarger.y_filter_shift+=1.),Box::new(|p|p.print_render.density_curves_morph.gamma_factor+=0.1),
   Box::new(|p|p.film_render.dir_couplers.amount+=0.1),Box::new(|p|p.film_render.grain.seed+=1),
   Box::new(|p|p.film_render.grain.coordinate_origin=Some([1,0])),Box::new(|p|p.film_render.halation.boost_ev+=1.),
   Box::new(|p|p.film_render.development_time=Some(8.)),Box::new(|p|p.print_render.development_time=Some(3.)),
   Box::new(|p|p.io.input_color_space="Display P3".into()),Box::new(|p|p.io.output_color_space="Display P3".into()),
   Box::new(|p|p.scanner.unsharp_mask=[0.5,0.6]),Box::new(|p|p.settings.lut_resolution+=1),
  ];
  for change in changes{let mut changed=p.clone();change(&mut changed);assert_ne!(original,key(&changed));}
  for changed in [global_fields_configuration(&p,"other-film","paper",Some(0.25),4.25,123,"adapter",plan,plan),
    global_fields_configuration(&p,"film","other-paper",Some(0.25),4.25,123,"adapter",plan,plan),
    global_fields_configuration(&p,"film","paper",Some(0.5),4.25,123,"adapter",plan,plan),
    global_fields_configuration(&p,"film","paper",Some(0.25),5.,123,"adapter",plan,plan),
    global_fields_configuration(&p,"film","paper",Some(0.25),4.25,124,"adapter",plan,plan),
    global_fields_configuration(&p,"film","paper",Some(0.25),4.25,123,"other-adapter",plan,plan),
    global_fields_configuration(&p,"film","paper",Some(0.25),4.25,123,"adapter",TilePlan{rows:28,..plan},plan),
    global_fields_configuration(&p,"film","paper",Some(0.25),4.25,123,"adapter",plan,TilePlan{width:12,..plan})] {
      assert_ne!(Some(&original),changed.as_ref());
  }
 }

 #[cfg(unix)]
 #[test]
 #[ignore="Actual GPU cross-job reuse/cold equivalence, explicit native/GPU window required"]
 fn global_fields_cross_export_real_gpu(){
  let gpu=crate::mobile::full_chain_gpu().expect("This gate requires a real configured GPU backend");assert!(gpu.is_healthy());
  let original_data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data").canonicalize().unwrap();
  let root=std::env::temp_dir().join(format!("gpu-global-reuse-{}",std::process::id()));fs::create_dir(&root).unwrap();
  struct Cleanup(PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}let _cleanup=Cleanup(root.clone());
  fs::create_dir(root.join("files")).unwrap();fs::create_dir(root.join("cache")).unwrap();
  let data=root.join("files/engine-data");std::os::unix::fs::symlink(original_data,&data).unwrap();
  let(w,h)=(65u32,71u32);let input_bytes=(0..w*h*3).flat_map(|i|(0.01f32+(i%251)as f32/300.).to_le_bytes()).collect::<Vec<_>>();
  for (route,film_name,paper_name) in [("print","kodak_portra_400","kodak_portra_endura"),("print","kodak_trix","kodak_2302"),("direct","kodak_portra_400","kodak_portra_endura")] {
   let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.output_route=route.into();m.film_stock=film_name.into();m.paper_stock=paper_name.into();
   m.diffusion_filter="black_pro_mist".into();m.print_diffusion_filter="glimmerglass".into();m.auto_exposure=true;m.highlight_boost_ev=0.25;
   let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
   let params=m.runtime_for_film(&film);let mut outputs=Vec::new();
   // Unique checkpoint directories prove this is not same-job checkpoint resume.
   for (attempt,brightness,cache) in [(0,0.,true),(1,0.,true),(2,1.,true),(3,1.,false)] {
    let job=root.join(format!("job-{route}-{film_name}-{attempt}"));fs::create_dir(&job).unwrap();
    let input=job.join("input.rgb");fs::write(&input,&input_bytes).unwrap();let output=job.join("output.rgb");
    let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
    let metrics=crate::export_reuse::with_disk_reserve(cache.then_some(64*1024*1024),||export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,Some(&job.join("checkpoint")),w,h,128,brightness,&mut||false,&mut reporter,Some(true))).unwrap();
    assert!(metrics.gpu.active && metrics.gpu.gpu_batches>0);
    let hit=metrics.stages.iter().any(|s|s.stage=="gpu_global_fields_cache_hit");assert_eq!(hit,attempt==1||attempt==2,"route={route} attempt={attempt}");
    assert_eq!(metrics.stages.iter().any(|s|s.stage=="gpu_diffusion_prepass"),!hit);
    if attempt==0 {assert!(metrics.stages.iter().any(|s|s.stage=="gpu_global_fields_cache_committed"));}
    eprintln!("GLOBAL_FIELDS_REUSE route={route} film={film_name} attempt={attempt} cacheHit={hit} timeMs={} submits={} readBytes={} writeBytes={}",metrics.elapsed_ms,metrics.gpu.gpu_batches,metrics.spatial_bytes_read,metrics.spatial_bytes_written);
    outputs.push(fs::read(output).unwrap());fs::remove_dir_all(job).unwrap();
   }
   assert_eq!(outputs[0],outputs[1],"Cold vs fresh-job cache hit must preserve exact f32 output");
   assert_eq!(outputs[2],outputs[3],"Brightness reuse must equal a cold rerender with the same brightness");
  }
 }

 #[test]fn lower_budget_reduces_real_band_geometry(){let high=band_plan(2000,6000,20,384,128*1024*1024,4*1024*1024).unwrap();let low=band_plan(2000,6000,20,192,128*1024*1024,4*1024*1024).unwrap();assert!(low.rows<high.rows);assert!(low.estimated_bytes<high.estimated_bytes);assert!(low.estimated_bytes<=192*1024*1024);assert_eq!(low.expanded_rows,low.rows+40);}
 #[test]fn fixed_fields_and_halo_cannot_escape_budget(){assert_eq!(band_plan(8000,6000,500,128,128*1024*1024,0).unwrap_err().code,"GPU_MEMORY_BUDGET");assert!(band_plan(2000,6000,0,128,128*1024*1024,40*1024*1024).is_err());}
 #[test]fn binding_is_checked_separately(){assert_eq!(band_plan(2000,6000,20,512,1024,0).unwrap_err().code,"GPU_BINDING_LIMIT");}
 #[test]fn whole_frame_has_no_artificial_halo(){let p=band_plan(32,16,2000,128,128*1024*1024,0).unwrap();assert!(p.whole);assert_eq!(p.rows,16);assert_eq!(p.expanded_rows,16);}
 #[test]fn released_prepass_workspace_expands_device_main_tiles_without_cutting_halo(){
  // Recorded op10: full-size 50MP, Black Pro-Mist0.5, 415MiB budget.
  // Exact conservative prepass reservation from the resolved diffusion plan.
  let (w,h,halo,budget,prepass_bytes)=(6144u32,8192u32,348u32,415u32,79_959_360u64);
  let before=tile_plan(w,h,halo,budget,128*1024*1024,prepass_bytes).unwrap();
  let small_pixels=prepass_bytes/192;
  let retained=small_pixels*36+std::mem::size_of::<spektrafilm_core::pipeline::DiffusionScatteredFields>()as u64;
  let after=tile_plan(w,h,halo,budget,128*1024*1024,retained).unwrap();
  // 301x301 (588 tiles) fit the old 256 B/px estimate. At 272 B/px that
  // geometry exceeds 415 MiB before the prepass workspace is released.
  // For this fixture verify optimality independently of the planner: try
  // every column count with the most rows possible using one fewer tile.
  let check_minimum = |plan: TilePlan, fields: u64| {
      let limit = u64::from(budget) * 1024 * 1024;
      assert!(plan.estimated_bytes <= limit);
      let tiles = tile_count(w,h,plan);
      for cols in 1..tiles {
          let rows = (tiles - 1) / cols;
          let ew = (w.div_ceil(cols) + 2 * halo).min(w);
          let eh = (h.div_ceil(rows) + 2 * halo).min(h);
          let bytes = FIXED_BYTES + fields + u64::from(ew) * u64::from(eh) * BAND_BYTES_PER_PIXEL;
          assert!(bytes > limit, "{cols}x{rows} also fits with {fields} B retained");
      }
  };
  check_minimum(before,prepass_bytes);
  check_minimum(after,retained);
  assert!(after.width>before.width&&after.rows>before.rows);
  assert_eq!(after.expanded_width,after.width+2*halo);
  assert_eq!(after.expanded_rows,after.rows+2*halo);
  assert!(w.div_ceil(after.width)*h.div_ceil(after.rows)<588);
  eprintln!("DEVICE_OP10_PHASE_BUDGET before={}x{} retained={retained} main={}x{} tiles={} bytes={}",before.width,before.rows,after.width,after.rows,w.div_ceil(after.width)*h.div_ceil(after.rows),after.estimated_bytes);
 }

 #[test]fn representative_camera_shapes_fit_real_two_dimensional_tiles(){
  for(w,h,halo,fields)in[(3072,4096,244,144*1024*1024),(3072,4096,244,218136576),(6144,8192,348,144*1024*1024),(6144,8192,348,230954304)]{
   let p=tile_plan(w,h,halo,512,128*1024*1024,fields).unwrap();
   assert!(p.width<w&&p.rows<h&&!p.whole);assert!(p.estimated_bytes<=512*1024*1024);
   assert_eq!(p.expanded_width,p.width+2*halo);assert_eq!(p.expanded_rows,p.rows+2*halo);
   eprintln!("TILE_PLAN {w}x{h} fields={fields} halo={halo} core={}x{} expanded={}x{} estimate={}",p.width,p.rows,p.expanded_width,p.expanded_rows,p.estimated_bytes);
  }
 }
 #[test]fn tiles_never_discard_halo_or_exceed_binding(){
  assert!(tile_plan(6144,8192,348,128,128*1024*1024,144*1024*1024).is_err());
  assert_eq!(tile_plan(3072,4096,244,512,1024,0).unwrap_err().code,"GPU_BINDING_LIMIT");
  let p=tile_plan(32,16,2000,128,128*1024*1024,0).unwrap();assert!(p.whole);assert_eq!((p.expanded_width,p.expanded_rows),(32,16));
 }
 #[test]
 fn io_wait_is_partitioned_without_double_counting_workers() {
    let t = Instant::now();
    let at = |n| t + std::time::Duration::from_millis(n);
    let original = TILE_IO_MS.with(|c| c.replace([0.;IO_STAGES.len()]));
    TileWorkers {
        read: Some((t, at(10), at(15))),
        write: Some((t, at(12))),
        backup: Some((t, at(13))),
    }.record(at(8), at(16));
    TileWorkers {
        read: None,
        write: Some((at(21), at(22))),
        backup: Some((at(23), at(27))),
    }.record(at(20), at(28));
    TileWorkers {
        read: None, write: Some((t, at(31))), backup: None,
    }.record(at(30), at(32));
    let v = TILE_IO_MS.with(|c| c.replace(original));
    assert_eq!(v[1], 18.);
    assert_eq!(&v[6..12], &[2., 5., 1., 4., 6., 0.]);
 }

 #[test]
 fn file_mapping_does_not_count_upload_time_as_read_time() {
    let start = Instant::now();
    let at = |n| start + std::time::Duration::from_millis(n);
    let original = TILE_IO_MS.with(|c| c.replace([0.; IO_STAGES.len()]));
    TileWorkers {
        read: Some((start, at(1), at(25))),
        ..TileWorkers::default()
    }.record(at(9), at(27));
    let v = TILE_IO_MS.with(|c| c.replace(original));
    assert_eq!(v[4], 1.);
    assert_eq!(&v[6..12], &[0., 16., 0., 0., 2., 0.]);
    assert_eq!(v[1], 18.);
 }

 #[test]
 fn recycled_tile_rejects_nonfinite_short_and_oversized_sources() {
    let path = std::env::temp_dir().join(format!("gpu-read-recycle-{}.rgb", std::process::id()));
    let mut v: Vec<f32> = (0..11*13*3).map(|i| i as f32 - 211.).collect();
    let write = |a: &[f32]| fs::write(&path, a.iter().flat_map(|v|v.to_le_bytes()).collect::<Vec<_>>()).unwrap();
    write(&v);
    let mut storage = read_tile(&path,13,11,[0,0,13,11],Vec::new()).unwrap().into_pixels();
    let address = storage.as_ptr();
    for rect @ [x,y,w,h] in [[10,9,3,2], [1,1,11,9], [0,0,13,11]] {
        let tile = read_tile(&path,13,11,rect,storage).unwrap();
        assert_eq!(tile.as_ptr(), address);
        let expected = (y..y+h).flat_map(|r| v[((r*13+x)*3) as usize..((r*13+x+w)*3) as usize].iter().copied()).collect::<Vec<_>>();
        assert_eq!(&tile[..], &expected[..]);
        storage = tile.into_pixels();
    }
    *v.last_mut().unwrap() = f32::NAN;
    write(&v);
    assert!(read_tile(&path,13,11,[10,9,3,2],storage).is_err());
    assert!(read_tile(&path,13,11,[0,0,13,11],Vec::new()).is_err());
    write(&v[..v.len()-1]);
    assert!(read_tile(&path,13,11,[0,0,1,1],Vec::new()).is_err());
    assert!(read_tile(&path,u32::MAX,u32::MAX,[0,0,1,1],Vec::new()).is_err());
    fs::remove_file(path).unwrap();
 }

 #[test]fn rectangular_spool_strides_short_tails_and_exposure_preserve_order(){
  let root=std::env::temp_dir().join(format!("gpu-tile-io-{}",std::process::id()));fs::create_dir_all(&root).unwrap();
  let input=root.join("in.rgb");let output=root.join("out.rgb");let _=fs::remove_file(&output);
  let(w,h)=(13u32,11u32);let values:Vec<f32>=(0..w*h*3).map(|n|n as f32/100.).collect();fs::write(&input,values.iter().flat_map(|v|v.to_le_bytes()).collect::<Vec<_>>()).unwrap();
  let mut out=ExportOutputWriter::create(&output, w, h, false).unwrap();let mut written=0;
  for y in (0..h).step_by(4){for x in (0..w).step_by(5){let right=(x+5).min(w);let end=(y+4).min(h);let left=x.saturating_sub(2);let top=y.saturating_sub(2);let ew=(right+2).min(w)-left;let eh=(end+2).min(h)-top;
   let v=read_rect(&input,w,h,left,top,ew,eh).unwrap();let rendered=spektrafilm_math::image::ImageBuf::from_data(ew,eh,v.iter().map(|&v|spektrafilm_math::precision::from_f64(v as f64)).collect());
   written+=write_core(&mut out,&rendered,w,left,top,x,y,right,end,0.5,&mut||false,None,None).unwrap();
  }}let _ = out.into_file().unwrap();assert_eq!(written,w as u64*h as u64*12);
  assert_eq!(fs::read(&output).unwrap(),values.iter().flat_map(|v|(v*0.5).to_le_bytes()).collect::<Vec<_>>());
  assert!(read_rect(&input,w,h,12,0,2,1).is_err());assert!(read_rect(&input,w,h,0,10,1,2).is_err());
  let _=fs::remove_dir_all(root);
 }

 #[test]fn reported_device_op71_black_pro_mist_plan_is_budget_bounded(){
  // Reproduce 2026-11-05 op71 START, not a synthetic Glimmerglass substitute.
  // All photographic values are MobileParams defaults except these explicit fields.
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
  let mut mobile=crate::mobile::MobileParams::default();mobile.mode="export".into();mobile.memory_budget_mi_b=512;mobile.diffusion_filter="black_pro_mist".into();mobile.print_exposure_ev=-0.44000006;mobile.scan_sharpen_radius=0.699999988079071;
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&mobile.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&mobile.paper_stock).unwrap();
  let mut params=mobile.runtime_for_film(&film);params.settings.use_enlarger_lut=true;params.settings.use_scanner_lut=true;params.settings.lut_resolution=33;
  let pipe=Pipeline::new_with_spectral(film,paper,params,&data).unwrap();
  for(w,h,strength,op)in[(6144,8192,0.5,71),(3072,4096,1.600000023841858,86)]{
   let mut params=pipe.params.clone();params.camera.diffusion_filter.strength=strength as f32;let pipe=pipe.clone().with_params(params);
   let halo=pipe.banded_halo_pixels(35.*1000./w.max(h)as f32);let fields=pipe.gpu_diffusion_working_bytes(w,h).unwrap();
   let p=tile_plan(w,h,halo,512,128*1024*1024,fields).unwrap();assert!(p.width<w&&p.rows<h);assert!(p.estimated_bytes<=512*1024*1024);
   eprintln!("DEVICE_OP{op}_PLAN {w}x{h} black_pro_mist{strength} halo={halo} fields={fields} core={}x{} expanded={}x{} estimate={}",p.width,p.rows,p.expanded_width,p.expanded_rows,p.estimated_bytes);
  }
 }


 #[test]fn adaptive_shapes_use_real_budget_and_global_io_without_transposing_pixels(){
  for(w,h,halo,budget)in[(6144u32,8192u32,348u32,415u32),(8192,6144,89,415),(640,8192,4,128),(8192,640,4,128)] {
   let p=tile_plan(w,h,halo,budget,128*1024*1024,0).unwrap();
   assert!(p.estimated_bytes<=budget as u64*1024*1024);
   let chosen=tile_cost(w,h,halo,p.width,p.rows);
   let available=(budget as u64*1024*1024-FIXED_BYTES)/BAND_BYTES_PER_PIXEL;
   for cw in 1..=w {
    if cw>1024&&cw!=w {continue;}
    let ew=(cw as u64+halo as u64*2).min(w as u64);
    let mh=(available/ew).min(h as u64);
    let ch=if mh==h as u64{mh}else{mh.saturating_sub(halo as u64*2).min(1024)};
    if ch==0 {continue;}
    assert!(chosen<=tile_cost(w,h,halo,cw,ch as u32));
   }
   eprintln!("ADAPTIVE_PLAN {w}x{h} halo={halo} core={}x{} cost={chosen:?}",p.width,p.rows);
  }
 }
 #[test]
 fn aborted_and_failed_write_queues_never_report_completion() {
    let q = WriteQueue::new();
    {
        let _guard = WriteQueueAbortGuard { queue: Some(&q) };
        q.state.lock().unwrap().in_flight_bytes = 123;
    }
    assert!(q.finish(&mut || false).is_err());
    assert_eq!(q.state.lock().unwrap().in_flight_bytes, 0);
    let q = WriteQueue::new();
    q.state.lock().unwrap().error = Some(err("ENGINE_PANIC"));
    assert_eq!(q.finish(&mut || false).unwrap_err().code, "ENGINE_PANIC");
    let q = WriteQueue::new();
    q.finish(&mut || false).unwrap();
    assert!(q.state.lock().unwrap().closed);
 }

 #[cfg(unix)]
 #[test]
 #[ignore = "Serial GPU export with the Android worker pool, scratch files and a live FilmLog lease"]
 fn pooled_film_log_repeatability() {
    let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data").canonicalize().unwrap();
    let root = std::env::temp_dir().join(format!("pooled-filmlog-{}", std::process::id()));
    fs::create_dir(&root).unwrap();
    struct Cleanup(PathBuf);
    impl Drop for Cleanup { fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); } }
    let _cleanup = Cleanup(root.clone());
    fs::create_dir(root.join("files")).unwrap();
    fs::create_dir(root.join("cache")).unwrap();
    let local = root.join("files/data");
    std::os::unix::fs::symlink(data, &local).unwrap();
    let (w, h) = (1536u32, 2048u32);
    let mut m = crate::mobile::MobileParams::default();
    m.mode = "export".into();
    m.film_stock = "kodak_portra_400".into();
    m.paper_stock = "kodak_portra_endura".into();
    m.auto_exposure = true;
    m.diffusion_filter = "off".into();
    m.film_format_mm = 35. * h as f64 / 8192.;
    let film = spektrafilm_core::profile::load_profile_by_name(&local, &m.film_stock).unwrap();
    let paper = spektrafilm_core::profile::load_profile_by_name(&local, &m.paper_stock).unwrap();
    let mut params = m.runtime_for_film(&film);
    params.camera.pixel_size_um_override = Some(35000. / 8192.);
    let input = root.join("input.rgb");
    let mut file = File::create(&input).unwrap();
    for y in 0..h {
        let row: Vec<u8> = (0..w*3).flat_map(|i| (0.03f32 + ((i*17+y*23)%997) as f32 / 1100.).to_le_bytes()).collect();
        file.write_all(&row).unwrap();
    }
    drop(file);
    let pool = rayon::ThreadPoolBuilder::new().num_threads(4).build().unwrap();
    let mut reference = None;
    let small_pool = rayon::ThreadPoolBuilder::new().num_threads(2).build().unwrap();
    for (i, mode) in ["cold", "hit", "corrupt_tail", "serial", "two_workers"].into_iter().enumerate() {
        if mode == "corrupt_tail" {
            // Corrupt only the last segment. Several earlier output tiles
            // (and possibly a partial rolling checkpoint) already exist
            // when the prefetch fails. No such output may survive replay.
            let path = root.join("cache/film-export-filmlog-reuse-v1/image.bin");
            let mut image = OpenOptions::new().write(true).open(path).unwrap();
            image.seek(SeekFrom::End(-4)).unwrap();
            image.write_all(&123.5f32.to_le_bytes()).unwrap();
        }
        let job = root.join(mode);
        fs::create_dir(&job).unwrap();
        let output = job.join("output.rgb");
        let run = || {
            // Hold the grid fixed across cache admission. Without the cap
            // the extra 5 MiB would cost a tile on this small fixture and
            // the production planner would correctly decline the lease.
            struct Reset(Option<u32>);
            impl Drop for Reset {
                fn drop(&mut self) { FILMLOG_TEST_CORE_ROWS.set(self.0); }
            }
            let _reset = Reset(FILMLOG_TEST_CORE_ROWS.replace(Some(448)));
            let mut reporter = crate::streamed_progress::Reporter::new(|_| {});
            crate::export_reuse::with_disk_reserve((!matches!(mode, "serial" | "two_workers")).then_some(64*1024*1024), || {
                export_with_split(&params, &m.film_stock, &m.paper_stock, &film, &paper, &local,
                    &input, &output, Some(&job.join("checkpoint")), w, h, 512, 0.5, &mut || false,
                    &mut reporter, Some(true))
            }).unwrap()
        };
        let metrics = match mode {
            "serial" => run(),
            "two_workers" => small_pool.install(run),
            _ => pool.install(run),
        };
        assert!(metrics.gpu.active && metrics.gpu.gpu_batches > 0);
        let counters = metrics.gpu.export_counters.expect("per-export counters");
        assert_eq!(counters[..3].iter().sum::<u64>(), metrics.gpu.gpu_batches);
        assert!(counters[2] > 0);
        if mode == "hit" { assert_eq!(counters[1], 0); }
        else { assert!(counters[1] > 0); }
        for name in ["in_map_acquire", "in_map_fill", "in_source_io",
            "in_readback_wait", "in_readback_copy", "in_queue_capacity"] {
            let elapsed = metrics.stages.iter().find(|s| s.stage == name).unwrap().elapsed_ms;
            assert!(elapsed.is_finite() && elapsed >= 0., "{name} = {elapsed}");
        }
        eprintln!("POOL counters={counters:?}");
        eprintln!("POOL mode={mode} ms={:.1} submits={} {:?}", metrics.elapsed_ms, metrics.gpu.gpu_batches,
            metrics.stages.iter().map(|s| (s.stage, s.elapsed_ms.round() as u64)).collect::<Vec<_>>());
        let expected = ["gpu_film_log_cache_committed", "gpu_film_log_cache_hit",
            "gpu_film_log_cache_corrupt_replayed", "gpu_film_log_cache_unavailable",
            "gpu_film_log_cache_unavailable"];
        #[cfg(all(feature="precision-f64", not(feature="resource-audit")))]
        if mode == "two_workers" {
            assert!(metrics.stages.iter().any(|s| s.stage == "in_backup_worker" && s.elapsed_ms > 0.));
            assert_eq!(counters[6..9], [0; 3]);
        }
        assert!(metrics.stages.iter().any(|s| s.stage == expected[i]));
        #[cfg(feature="precision-f64")]
        if matches!(mode, "cold" | "hit") {
            assert!(metrics.stages.iter().any(|s| s.stage == "in_backup_worker"));
            assert!(metrics.stages.iter().any(|s| s.stage == "in_read_worker" && s.elapsed_ms > 0.));
            let ms = |name: &str| metrics.stages.iter().find(|s| s.stage == name).unwrap().elapsed_ms;
            assert!(counters[6] + counters[7] > 0);
            assert!(ms("in_map_fill") > 0.);
            assert!(ms("in_queue_capacity") <= ms("in_wait_write") + 0.001);
            let parts = IO_STAGES[6..12].iter().map(|&name| ms(name)).sum::<f64>();
            assert!((ms("in_io_tail") - parts).abs() < 0.001);
        }
        // FilmLog is scratch. The durable barrier belongs to the final
        // checkpoint. Every route must publish it and agree byte-for-byte.
        assert!(metrics.stages.iter().any(|s| s.stage == "in_result_sync"));
        assert!(job.join("checkpoint").join(GPU_CHECKPOINT_DIR).join("manifest.json").is_file());
        let bytes = fs::read(&output).unwrap();
        assert_eq!(bytes.len(), w as usize * h as usize * 12);
        if let Some(original) = &reference {
            assert!(original == &bytes, "f32 output changed on {mode}");
        } else { reference = Some(bytes); }
    }
 }

 #[test]
 #[ignore = "Controlled multi-megapixel GPU comparison; explicit resource window required"]
 fn film_log_same_input_benchmark(){
  compare_film_log_split(1536,2048,"glimmerglass");
 }

 #[test]
 fn grain_and_wide_halation_match_both_export_plans(){
  if crate::mobile::full_chain_gpu().is_none() {
   assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"));return;
  }
  // Keep grain enabled so small exposure changes that alter particle counts
  // are observable. Odd dimensions also exercise the last reduced cell.
  compare_film_log_split(257,263,"off");
 }

 fn compare_film_log_split(w:u32,h:u32,filter:&str){
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
  let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.diffusion_filter=filter.into();
  // Synthetic field at the recorded 50MP pixel pitch.
  m.film_format_mm=35.*h as f64/8192.;
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
  let params=m.runtime_for_film(&film);let root=std::env::temp_dir().join(format!("filmlog-benchmark-{w}x{h}-{}",std::process::id()));fs::create_dir(&root).unwrap();
  struct Cleanup(PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}let _cleanup=Cleanup(root.clone());
  let input=root.join("input.rgb");let mut file=File::create(&input).unwrap();
  for y in 0..h {let row:Vec<u8>=(0..w*3).flat_map(|i|(0.03f32+((i*17+y*23)%997)as f32/1100.).to_le_bytes()).collect();file.write_all(&row).unwrap();}drop(file);
  let mut paths=Vec::new();
  for split in [false,true] {
   let out=root.join(format!("output-{split}.rgb"));let mut reporter=crate::streamed_progress::Reporter::new(|_|{});let at=Instant::now();
   let metrics=export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&out,None,w,h,512,0.,&mut||false,&mut reporter,Some(split)).unwrap();
   assert!(metrics.gpu.active&&metrics.gpu.gpu_batches>0);assert_eq!(fs::metadata(&out).unwrap().len(),w as u64*h as u64*12);
   eprintln!("FILMLOG_BENCH split={split} size={w}x{h} pitch={} milliseconds={} submits={} bytesRead={} bytesWritten={} scratchPeak={}",35.*1000./8192.,at.elapsed().as_millis(),metrics.gpu.gpu_batches,metrics.spatial_bytes_read,metrics.spatial_bytes_written,metrics.peak_logical_scratch_bytes);
   paths.push(out);
  }
  let(mut a,mut b)=(File::open(&paths[0]).unwrap(),File::open(&paths[1]).unwrap());let(mut av,mut bv)=(vec![0u8;w as usize*12],vec![0u8;w as usize*12]);let(mut max,mut squares)=(0f64,0f64);
  for _ in 0..h {a.read_exact(&mut av).unwrap();b.read_exact(&mut bv).unwrap();for(x,y)in av.chunks_exact(4).zip(bv.chunks_exact(4)){let d=(f32::from_le_bytes(x.try_into().unwrap())-f32::from_le_bytes(y.try_into().unwrap())).abs()as f64;assert!(d.is_finite());max=max.max(d);squares+=d*d;}}
  let rms=(squares/(w as f64*h as f64*3.)).sqrt();eprintln!("FILMLOG_BENCH_COMPARE max={max} rms={rms} sameInput=true sameEffects=true sameResolution=true");
  assert!(max<0.00002,"same GPU model split regression max={max}");
 }

 #[test]fn fifty_megapixel_glimmerglass_admits_bounded_plan(){
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");let mut m=crate::mobile::MobileParams::default();m.film_format_mm=93.12;m.diffusion_filter="glimmerglass".into();m.diffusion_strength=0.5;
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();let p=Pipeline::new_with_spectral(film.clone(),paper,m.runtime_for_film(&film),&data).unwrap();
  let(w,h,budget,binding)=(8192,6144,512,128*1024*1024);let old=p.gpu_diffusion_working_bytes(w,h).unwrap();assert!(tile_plan(w,h,0,budget,binding,old).is_err());let (camera,_)=p.gpu_diffusion_plans(w,h);let camera=camera.unwrap();assert_eq!((camera.d,camera.small_w,camera.small_h),(3,2731,2048));
  let cap=u64::from(budget)*1024*1024/BAND_BYTES_PER_PIXEL;let fields=cap*36+p.gpu_halation_working_bytes(w,h).unwrap();let radius=camera.sigmas.iter().map(|s|(3.0_f32*s).ceil().min(256.)as u32).max().unwrap();
  let band=spektrafilm_core::pipeline::disk_diffusion::plan(camera.small_w,camera.small_h,radius,budget,binding,fields).unwrap();assert!(band.rows>128);assert!(band.estimated_bytes<=512*1024*1024);assert!(tile_plan(w,h,0,budget,binding,fields).is_ok());eprintln!("FIFTY_MP_DIFFUSION_PLAN rows={} estimate={} old={}",band.rows,band.estimated_bytes,old);
 }
 #[test]
 fn real_gpu_direct_tail_matches_cpu_gamut_with_full_chain_reference() {
    let Some(gpu)=crate::mobile::full_chain_gpu() else {
        assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1")); return;
    };
    let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let load=|name|spektrafilm_core::profile::load_profile_by_name(&data,name).unwrap();
    let root=std::env::temp_dir().join(format!("direct-gamut-{}",std::process::id()));
    struct Cleanup(PathBuf);
    impl Drop for Cleanup {fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
    fs::create_dir(&root).unwrap();
    let _drop=Cleanup(root.clone());
    let (w,h)=(173u32,119u32);
    let input=root.join("input");
    fs::write(&input,(0..w*h*3).flat_map(|i|{
        let linear=match i%131 {0=>-0.02f32,1=>4.,2=>0.,3=>2.,4=>0.00001,
            _=>((i*137)%263)as f32/250.};
        linear.to_le_bytes()
    }).collect::<Vec<_>>()).unwrap();
    for (stock,paper_name,mm) in [("kodak_trix","kodak_2302",8.),
        ("kodak_doublex","kodak_2302",35.),("kodak_portra_400","kodak_portra_endura",35.),
        ("fujifilm_velvia_50","kodak_portra_endura",35.),("kodak_ektachrome_100","kodak_portra_endura",35.)] {
        let (film,paper)=(load(stock),load(paper_name));
        let mut m=crate::mobile::MobileParams::default();
        m.film_stock=stock.into();m.paper_stock=paper_name.into();m.output_route="direct".into();
        m.mode="export".into();m.film_format_mm=mm;m.output_gamut=true;m.auto_exposure=false;
        let mut params=m.runtime_for_film(&film);
        params.camera.pixel_size_um_override=Some(mm as f32*1000./8192.);
        let pipe=Pipeline::new_with_spectral(film.clone(),paper.clone(),params.clone(),&data).unwrap().with_export_optics();
        assert!(pipe.params.io.scan_film && pipe.can_finish_export_on_device(),"{stock}");
        for mode in 0..6 {
            let mut p=params.clone();
            match mode {0=>p.io.preserve_output_highlights=true,1=>p.scanner.lens_blur=1.,
                2=>p.scanner.unsharp_mask=[0.8,0.5],3=>p.io.output_cctf_encoding=true,
                4=>p.gpu_render_mode=GpuRenderMode::Reference,_=>p.io.output_color_space="Display P3".into()}
            assert!(!pipe.clone().with_params(p).can_finish_export_on_device());
        }
        let render=|params: &spektrafilm_core::params::RuntimeParams,split,cpu| {
            CPU_FINISH.with(|v|v.set(cpu));
            let output=root.join(format!("{stock}-{split}-{cpu}"));
            let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
            let metrics=export_with_split(params,stock,paper_name,&film,&paper,&data,&input,&output,None,
                w,h,384,0.,&mut||false,&mut reporter,Some(split)).unwrap();
            assert!(metrics.gpu.active);
            let bytes=fs::read(&output).unwrap();
            fs::remove_file(output).unwrap();
            assert_eq!(bytes.len(),(w*h*12)as usize);
            bytes.chunks_exact(4).map(|v|f32::from_le_bytes(v.try_into().unwrap())).collect::<Vec<_>>()
        };
        let reference=render(&params,false,false);
        let transfer=render(&params,true,true);
        let candidate=render(&params,true,false);

        if stock=="kodak_portra_400" {
            // Exercise the actual WGSL inhibition kernel against a single, uncropped
            // reference. Odd image height places a short last tile after three seams.
            struct ResetRows(Option<u32>);
            impl Drop for ResetRows {
                fn drop(&mut self){ FILMLOG_TEST_CORE_ROWS.set(self.0); CPU_FINISH.set(false); }
            }
            let _rows=ResetRows(FILMLOG_TEST_CORE_ROWS.replace(Some(36)));
            let mut off=None;
            for (core,weight) in [(0.,0.),(0.,0.35),(0.00001,0.35)] {
                let mut tail=params.clone();
                let dir=&mut tail.film_render.dir_couplers;
                dir.active=true;
                dir.diffusion_size_um=core;
                dir.diffusion_tail_weight=weight;
                dir.diffusion_tail_um=20.;
                let whole=render(&tail,false,true);
                let sliced=render(&tail,true,true);
                assert!(whole.iter().chain(&sliced).all(|v| v.is_finite()));
                let worst=whole.iter().zip(&sliced).map(|(a,b)|(a-b).abs()).fold(0f32,f32::max);
                eprintln!("DIR_SEAMS core={core} weight={weight} max_linear={worst}");
                assert!(worst < 0.00002);
                if let Some(ref inactive)=off {
                    assert_ne!(&whole,inactive,"fixture must actually exercise DIR tails");
                } else {off=Some(whole);}
            }
        }
        let max_transfer=reference.iter().zip(&transfer).map(|(a,b)|(a-b).abs()).fold(0f32,f32::max);
        eprintln!("DIRECT_TRANSFER stock={stock} max_linear={max_transfer}");
        assert!(max_transfer<0.00002);
        let mut max=0f32;let mut codes=0f32;let mut absolute=0f64;
        let code=|x:f32| {let v=x.clamp(0.,1.);255.*if v<=0.0031308 {12.92*v} else {1.055*v.powf(1./2.4)-0.055}};
        for (a,b) in reference.iter().copied().zip(candidate){
            assert!(a.is_finite()&&b.is_finite());
            max=max.max((a-b).abs());let d=(code(a)-code(b)).abs();
            codes=codes.max(d);absolute+=f64::from(d);
        }
        let mean=absolute/reference.len()as f64;
        eprintln!("DIRECT_GAMUT stock={stock} mm={mm} max_linear={max} max_srgb_codes={codes} mean_srgb_codes={mean}");
        assert!(codes<=1.0 && mean<=0.05,"{stock} max={codes} mean={mean}");
    }
    assert!(gpu.is_healthy());
 }
 #[test]fn bounded_diffusion_matches_resident_dual_filter_export_and_cleans(){
  let gpu=crate::mobile::full_chain_gpu().expect("real WGSL software/hardware adapter required");
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
  let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.grain_amount=0.;m.diffusion_filter="glimmerglass".into();m.print_diffusion_filter="black_pro_mist".into();m.print_diffusion_strength=0.5;m.diffusion_strength=0.5;
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();let params=m.runtime_for_film(&film);let(w,h)=(97u32,113u32);
  let root=std::env::temp_dir().join(format!("bounded-diffusion-export-{}",std::process::id()));fs::create_dir(&root).unwrap();
  struct Cleanup(PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);FORCE_DISK_DIFFUSION.with(|v|v.set(false));}}let _cleanup=Cleanup(root.clone());
  let input=root.join("input.rgb");fs::write(&input,(0..w*h*3).flat_map(|i|(0.01f32+(i%251)as f32/300.).to_le_bytes()).collect::<Vec<_>>()).unwrap();let mut outputs=Vec::new();
  for disk in [false,true]{FORCE_DISK_DIFFUSION.with(|v|v.set(disk));let output=root.join(format!("out-{disk}"));let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
   let metrics=export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,None,w,h,256,0.,&mut||false,&mut reporter,Some(true)).unwrap();assert!(metrics.gpu.active);assert!(metrics.spatial_peak_explicit_buffer_bytes<=256*1024*1024);if disk{assert!(metrics.stages.iter().any(|s|s.stage=="gpu_diffusion_disk_prepass"));assert!(metrics.stages.iter().any(|s|s.stage=="in_print_from_log"));}
   outputs.push(fs::read(output).unwrap().chunks_exact(4).map(|b|f32::from_le_bytes(b.try_into().unwrap())).collect::<Vec<_>>());assert!(!fs::read_dir(&root).unwrap().any(|e|e.unwrap().path().extension().is_some_and(|e|e=="diffusion")));
  }
  let max=outputs[0].iter().zip(&outputs[1]).map(|(a,b)|(a-b).abs()).fold(0f32,f32::max);assert!(max<0.00002,"disk full export max={max}");
  let mut checks=0;let output=root.join("cancel");let mut reporter=crate::streamed_progress::Reporter::new(|_|{});let e=export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,None,w,h,256,0.,&mut||{checks+=1;checks>30},&mut reporter,Some(true)).unwrap_err();assert_eq!(e.code,"CANCELLED");assert!(!output.exists());assert!(!fs::read_dir(&root).unwrap().any(|e|e.unwrap().path().extension().is_some_and(|e|e=="diffusion")));assert!(gpu.is_healthy());
  eprintln!("BOUNDED_DIFFUSION_FULL_EXPORT max={max} dual=true cleanup=true cancellation=true");
 }
 #[test]fn split_spool_preserves_full_size_effects_and_owned_cleanup(){
  let Some(gpu)=crate::mobile::full_chain_gpu() else {
   assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"));return;
  };assert!(gpu.is_healthy());
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
  let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.grain_amount=0.;m.diffusion_filter="black_pro_mist".into();m.print_diffusion_filter="glimmerglass".into();
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
  let params=m.runtime_for_film(&film);let(w,h)=(257u32,263u32);
  let root=std::env::temp_dir().join(format!("gpu-filmlog-split-{}",std::process::id()));fs::create_dir(&root).unwrap();
  struct Cleanup(PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}let _cleanup=Cleanup(root.clone());
  let input=root.join("input.rgb");fs::write(&input,(0..w*h*3).flat_map(|i|(0.01f32+(i%251)as f32/300.).to_le_bytes()).collect::<Vec<_>>()).unwrap();
  let mut outputs=Vec::new();
  for split in [false,true] {
   let output=root.join(format!("out-{split}.rgb"));
   let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
   let metrics=export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,None,w,h,128,0.,&mut||false,&mut reporter,Some(split)).unwrap();
   assert!(metrics.gpu.active);assert!(metrics.gpu.gpu_batches>0);assert_eq!(fs::metadata(&output).unwrap().len(),w as u64*h as u64*12);
   assert!(!output.with_extension("gpu-film-log.rgb").exists());
   assert_eq!(metrics.peak_logical_scratch_bytes,if split {w as u64*h as u64*if Pipeline::new(film.clone(),paper.clone(),params.clone()).gpu_physical_components(w,h).is_some(){
       if cfg!(any(feature="resource-audit",target_endian="big")) || params.gpu_render_mode.is_reference(){52}else{36}
   }else{12}}else{0});
   outputs.push(fs::read(&output).unwrap().chunks_exact(4).map(|b|f32::from_le_bytes(b.try_into().unwrap())).collect::<Vec<_>>());
  }
  let max=outputs[0].iter().zip(&outputs[1]).map(|(a,b)|(a-b).abs()).fold(0f32,f32::max);
  // Same GPU pipeline, but whole diffusion and external-field reduction order
  // can differ by float rounding. This is a numerical regression bound, not a
  // perceptual-quality or CPU-equality claim.
  assert!(max<0.00002,"split vs whole max={max}");
  let output=root.join("cancel.rgb");let cancel_flag=std::cell::Cell::new(false);
  let mut reporter=crate::streamed_progress::Reporter::new(|e|{if e.gpu.and_then(|g|g.phase)==Some("dir"){cancel_flag.set(true);}});
  let error=export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,None,w,h,128,0.,&mut||cancel_flag.get(),&mut reporter,Some(true)).unwrap_err();
  assert_eq!(error.code,"CANCELLED");assert!(!output.exists());assert!(!output.with_extension("gpu-film-log.rgb").exists());assert!(gpu.is_healthy());
  let output=root.join("collision.rgb");let log=output.with_extension("gpu-film-log.rgb");fs::write(&log,b"foreign fixture").unwrap();
  let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
  assert!(export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,None,w,h,128,0.,&mut||false,&mut reporter,Some(true)).is_ok());
  assert_eq!(fs::read(&log).unwrap(),b"foreign fixture");assert!(output.exists());
  assert_ne!(film_log_attempt_path(&output),film_log_attempt_path(&output));
  assert!(!fs::read_dir(&root).unwrap().any(|e|e.unwrap().file_name().to_string_lossy().contains("gpu-film-log-")),"owned attempt spools must be cleaned");
  let foreign=root.join("foreign-output.rgb");fs::write(&foreign,b"foreign-output").unwrap();
  let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
  assert!(export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&foreign,None,w,h,128,0.,&mut||false,&mut reporter,Some(true)).is_err());
  assert_eq!(fs::read(&foreign).unwrap(),b"foreign-output");
  eprintln!("GPU_FILMLOG_SPOOL_PASS max={max} fullsize={w}x{h} dualfilters cancellation cleanup collision_preserved");
 } #[test]fn staged_cinestill_main_plans_fit_representative_megapixels(){
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
  let mut m=crate::mobile::MobileParams::default();m.film_stock="cinestill_800t".into();m.paper_stock="kodak_2383".into();m.diffusion_filter="black_pro_mist".into();m.diffusion_strength=2.;
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
  let pipe=Pipeline::new(film.clone(),paper,m.runtime_for_film(&film));
  // Deliberately conservative fixed retained reservation, not measured RSS.
  for (w,h) in [(2000,3000),(3072,4096),(4000,6000),(6000,8000)] {
   let halo=pipe.gpu_scattered_raw_halo(w,h);let p=tile_plan(w,h,halo,512,128*1024*1024,160*1024*1024).unwrap();
   assert!(p.estimated_bytes<=512*1024*1024);assert!(p.width>0&&p.rows>0);assert!(pipe.gpu_physical_components(w,h).is_some());
   let tasks=spatial_tiles(&pipe,w,h,p).unwrap();assert!(tasks>0);
   eprintln!("STAGED_MAIN_PLAN {w}x{h} halo={halo} core={}x{} bytes={} physicalTiles={tasks}",p.width,p.rows,p.estimated_bytes);
  }
 }
 #[test]fn cinestill_staged_prefix_matches_resident_and_cleans_up(){
  let Some(gpu)=crate::mobile::full_chain_gpu() else {
   assert_ne!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"));return;
  };assert!(gpu.is_healthy());
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
  let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.film_stock="cinestill_800t".into();m.paper_stock="kodak_2383".into();m.grain_amount=0.;m.diffusion_filter="black_pro_mist".into();m.print_diffusion_filter="glimmerglass".into();
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
  // Exercise a scatter tail wide enough to trigger reduced sampling if
  // the physical ScatteredRaw stage ever opts into export halation.
  m.scatter_size=3.;
  let mut params=m.runtime_for_film(&film);params.camera.pixel_size_um_override=Some(35_000./6000.);let(w,h)=(257u32,263u32);
  assert!(Pipeline::new(film.clone(),paper.clone(),params.clone()).gpu_physical_components(w,h).is_some());
  let root=std::env::temp_dir().join(format!("gpu-cinestill-staged-{}",std::process::id()));fs::create_dir(&root).unwrap();
  struct Cleanup(PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}let _cleanup=Cleanup(root.clone());
  let input=root.join("input.rgb");fs::write(&input,(0..w*h*3).flat_map(|i|(0.01f32+(i%251)as f32/300.).to_le_bytes()).collect::<Vec<_>>()).unwrap();
  let mut outputs=Vec::new();
  for split in [false,true] {
   let output=root.join(format!("out-{split}.rgb"));
   let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
   let metrics=export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,None,w,h,128,0.,&mut||false,&mut reporter,Some(split)).unwrap();
   assert!(metrics.gpu.active);assert!(metrics.gpu.gpu_batches>0);assert_eq!(fs::metadata(&output).unwrap().len(),w as u64*h as u64*12);
   assert!(!output.with_extension("gpu-film-log.rgb").exists());
   let duration=|name:&str|metrics.stages.iter().find(|s|s.stage==name).unwrap().elapsed_ms;
   let axes=duration("in_physical_h")+duration("in_physical_v")+duration("in_physical_hv");
   let blend=duration("in_physical_accumulate");
   assert_eq!(axes>0.,split);
   assert_eq!(blend>0.,split);
   assert!(axes+blend<=duration("in_physical")+1e-6);
   assert_eq!(metrics.peak_logical_scratch_bytes,if split {w as u64*h as u64*if Pipeline::new(film.clone(),paper.clone(),params.clone()).gpu_physical_components(w,h).is_some(){
       if cfg!(any(feature="resource-audit",target_endian="big")) || params.gpu_render_mode.is_reference(){52}else{24}
   }else{12}}else{0});
   outputs.push(fs::read(&output).unwrap().chunks_exact(4).map(|b|f32::from_le_bytes(b.try_into().unwrap())).collect::<Vec<_>>());
  }
  let max=outputs[0].iter().zip(&outputs[1]).map(|(a,b)|(a-b).abs()).fold(0f32,f32::max);
  // Same GPU pipeline, but whole diffusion and external-field reduction order
  // can differ by float rounding. This is a numerical regression bound, not a
  // perceptual-quality or CPU-equality claim.
  assert!(max<0.00002,"split vs whole max={max}");
  let output=root.join("cancel.rgb");let cancel_flag=std::cell::Cell::new(false);
  let mut reporter=crate::streamed_progress::Reporter::new(|e|{if e.gpu.and_then(|g|g.phase)==Some("dir"){cancel_flag.set(true);}});
  let error=export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,None,w,h,128,0.,&mut||cancel_flag.get(),&mut reporter,Some(true)).unwrap_err();
  assert_eq!(error.code,"CANCELLED");assert!(!output.exists());assert!(!output.with_extension("gpu-film-log.rgb").exists());assert!(gpu.is_healthy());
  let output=root.join("collision.rgb");let log=output.with_extension("gpu-film-log.rgb");fs::write(&log,b"foreign fixture").unwrap();
  let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
  assert!(export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&output,None,w,h,128,0.,&mut||false,&mut reporter,Some(true)).is_ok());
  assert_eq!(fs::read(&log).unwrap(),b"foreign fixture");assert!(output.exists());
  assert_ne!(film_log_attempt_path(&output),film_log_attempt_path(&output));
  assert!(!fs::read_dir(&root).unwrap().any(|e|e.unwrap().file_name().to_string_lossy().contains("gpu-film-log-")),"owned attempt spools must be cleaned");
  let foreign=root.join("foreign-output.rgb");fs::write(&foreign,b"foreign-output").unwrap();
  let mut reporter=crate::streamed_progress::Reporter::new(|_|{});
  assert!(export_with_split(&params,&m.film_stock,&m.paper_stock,&film,&paper,&data,&input,&foreign,None,w,h,128,0.,&mut||false,&mut reporter,Some(true)).is_err());
  assert_eq!(fs::read(&foreign).unwrap(),b"foreign-output");
  eprintln!("GPU_FILMLOG_SPOOL_PASS max={max} fullsize={w}x{h} dualfilters cancellation cleanup collision_preserved");
 }
 #[test]fn actual_device_shapes_complete_on_gpu_when_large_validation_enabled(){
  if std::env::var("FILMROOM_LARGE_GPU_SMOKE").as_deref()!=Ok("1"){eprintln!("LARGE_GPU_NOT_RUN: set FILMROOM_LARGE_GPU_SMOKE=1 under the resource guard");return;}
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
  let selected=std::env::var("FILMROOM_LARGE_GPU_CASE").unwrap_or_else(|_|"both".into());assert!(["both","71","86"].contains(&selected.as_str()));
  let cancel_path=std::env::var_os("FILMROOM_GPU_TEST_CANCEL").map(PathBuf::from);
  for(w,h,strength,op)in[(3072u32,4096u32,1.600000023841858,86),(6144,8192,0.5,71)]{
   if selected!="both"&&selected!=op.to_string(){continue;}

   let base=std::env::var_os("FILMROOM_GPU_TEST_SCRATCH").map(PathBuf::from).expect("Large validation requires an explicitly disk-backed scratch directory");let root=base.join(format!("filmroom-large-gpu-{}-{op}",std::process::id()));fs::create_dir(&root).unwrap();
   struct Guard(PathBuf);impl Drop for Guard{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}let _guard=Guard(root.clone());
   let input=root.join("input.rgb");let output=root.join("output.rgb");let mut source=File::create(&input).unwrap();
   for y in 0..h{let row:Vec<u8>=(0..w*3).flat_map(|i|(0.01f32+((i*13+y*17)%251)as f32/180.).to_le_bytes()).collect();source.write_all(&row).unwrap();}drop(source);
   let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.memory_budget_mi_b=512;m.diffusion_filter="black_pro_mist".into();m.diffusion_strength=strength;m.print_exposure_ev=-0.44000006;m.scan_sharpen_radius=0.699999988079071;
   let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let params=m.runtime_for_film(&film);
   let fallback=std::cell::Cell::new(false);let started=Instant::now();let last_phase=std::cell::Cell::new("");let last_batch=std::cell::Cell::new((0,0));
   let result=crate::streamed::export_file_checkpointed(&data,&m.film_stock,&m.paper_stock,params,&input,&output,&root.join("scratch"),None,w,h,512,0.,true,||fallback.get()||cancel_path.as_ref().is_some_and(|p|p.exists()),|e|{if let Some(g)=e.gpu {if let Some(phase)=g.phase {if last_batch.replace((g.tile_index,g.batch_index))!=(g.tile_index,g.batch_index){eprintln!("DEVICE_OP{op}_BATCH tile={}/{} batch={} phase={phase} batchMs={} chainWaitMs={} confirmedSubmits={}",g.tile_index,g.tile_total,g.batch_index,g.batch_elapsed_ms,g.chain_wait_ms,g.completed_submits);}}if let Some(failed)=g.failed_phase {eprintln!("DEVICE_OP{op}_FAILED_PHASE {failed} elapsedMs={:?} tile={}/{} confirmedSubmits={}",g.failed_elapsed_ms,g.tile_index,g.tile_total,g.completed_submits);}}if last_phase.replace(e.phase)!=e.phase{eprintln!("DEVICE_OP{op}_PHASE {} elapsedSeconds={}",e.phase,started.elapsed().as_secs_f64());}if e.phase.ends_with("fallback"){fallback.set(true);eprintln!("DEVICE_OP{op}_UNEXPECTED_FALLBACK {}",e.phase);}}).unwrap();
   assert!(!fallback.get());assert!(result.gpu.active);assert_eq!(result.gpu.accelerated_stage,"tiled-chain");assert!(result.gpu.gpu_batches>0);assert_eq!(fs::metadata(&output).unwrap().len(),w as u64*h as u64*12);
   let mut file=File::open(&output).unwrap();let mut bytes=vec![0;w as usize*12];for _ in 0..h{file.read_exact(&mut bytes).unwrap();assert!(bytes.chunks_exact(4).all(|b|f32::from_le_bytes(b.try_into().unwrap()).is_finite()));}
   eprintln!("DEVICE_OP{op}_GPU_PASS shape={w}x{h} strength={strength} submits={} elapsedSeconds={} plannedBytes={} tiles={:?}",result.gpu.gpu_batches,started.elapsed().as_secs_f64(),result.spatial_peak_explicit_buffer_bytes,result.gpu_tiles);
  }
 }

 #[test]fn reported_step6_no_diffusion_geometry_explains_submit_count(){
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.memory_budget_mi_b=458;m.auto_exposure=true;m.diffusion_strength=1.3200000524520874;m.print_exposure_ev=-0.31999993;
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();let mut params=m.runtime_for_film(&film);
  // The reported geometry was captured with the reference optics.
  params.gpu_render_mode=spektrafilm_core::params::GpuRenderMode::Reference;
  let pipe=Pipeline::new_with_spectral(film,paper,params,&data).unwrap();let(w,h)=(3028,3572);let halo=pipe.banded_halo_pixels(35000./3572.);let fields=pipe.gpu_diffusion_working_bytes(w,h).unwrap();
  let old=band_plan(w,h,halo,458,128*1024*1024,fields).unwrap();let new=tile_plan(w,h,halo,458,128*1024*1024,fields).unwrap();assert_eq!(fields,0);assert_eq!(halo,213);assert_eq!(old.rows,34);assert_eq!(h.div_ceil(old.rows),106);assert_eq!(pipe.params.scanner.lens_blur,0.);assert_eq!(pipe.params.scanner.unsharp_mask,[0.,0.]);
  eprintln!("DEVICE_STEP6_PLAN halo={halo} oldCoreRows={} oldBands={} oldSubmitsPerBand=1 newCore={}x{} newTiles={} expanded={}x{} estimatedBytes={}",old.rows,h.div_ceil(old.rows),new.width,new.rows,w.div_ceil(new.width)*h.div_ceil(new.rows),new.expanded_width,new.expanded_rows,new.estimated_bytes);
 }

 #[test]fn isolated_op71_interior_tile_probe_when_enabled(){
  if std::env::var("FILMROOM_GPU_TILE_PROBE").as_deref()!=Ok("1"){eprintln!("OP71_TILE_PROBE_NOT_RUN");return;}
  let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.memory_budget_mi_b=512;m.diffusion_filter="black_pro_mist".into();m.diffusion_strength=0.5;m.print_exposure_ev=-0.44000006;
  let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();let mut params=m.runtime_for_film(&film);params.camera.pixel_size_um_override=Some(35000./8192.);params.film_render.grain.coordinate_origin=Some([0,0]);let pipe=Pipeline::new_with_spectral(film,paper,params,&data).unwrap();
  let plan=pipe.gpu_diffusion_plans(6144,8192).0.unwrap();
  let gpu=crate::mobile::full_chain_gpu().expect("Required GPU unavailable");let base=std::env::var_os("FILMROOM_GPU_TEST_SCRATCH").map(PathBuf::from).expect("Probe requires disk-backed scratch");
  struct Guard(PathBuf);impl Drop for Guard{fn drop(&mut self){let _=fs::remove_file(&self.0);}}
  let real_fields=std::env::var("FILMROOM_GPU_TILE_PROBE_REAL_FIELDS").as_deref()!=Ok("0");
  let fields=if real_fields {
   let input=base.join(format!("op71-probe-input-{}.rgb",std::process::id()));let _input_guard=Guard(input.clone());let mut source=File::create(&input).unwrap();
   for y in 0..8192u32{let row:Vec<u8>=(0..6144u32*3).flat_map(|i|(0.01f32+((i*13+y*17)%251)as f32/180.).to_le_bytes()).collect();source.write_all(&row).unwrap();}drop(source);
   let admitted=tile_plan(6144,8192,348,512,gpu.max_storage_buffer_binding_size(),pipe.gpu_diffusion_working_bytes(6144,8192).unwrap()).unwrap();let at=Instant::now();
   let fields=pipe.diffusion_scattered_fields_gpu_tiled_controlled(6144,8192,admitted.width,admitted.rows,|x,y,w,h|Some(read_rect(&input,6144,8192,x,y,w,h).unwrap()),||true,gpu).unwrap();
   eprintln!("OP71_PROBE_GLOBAL_PREPASS realFields=true elapsedSeconds={} submits={}",at.elapsed().as_secs_f64(),gpu.thread_submits());fields
  }else{
   // Optional synthetic field isolates scheduling only; never full-image proof.
   spektrafilm_core::pipeline::DiffusionScatteredFields{camera:Some(spektrafilm_core::pipeline::DiffusionScattered{disk:None,field:vec![0.25;plan.small_w as usize*plan.small_h as usize*3],small_w:plan.small_w,small_h:plan.small_h,d:plan.d,p_s:plan.p_s,crop:None}),enlarger:None,highlight_max_raw:None}
  };
  let(x,y,w,h)=(1101u32,136u32,1179u32,1180u32);let values:Vec<f32>=(0..w*h*3).map(|i|{let gx=x+(i/3)%w;let gy=y+(i/3)/w;let ch=i%3;0.01+(((gx*3+ch)*13+gy*17)%251)as f32/180.}).collect();
  let expected=base.join(format!("op71-probe-{}.rgb64",std::process::id()));let _guard=Guard(expected.clone());
  for repeat in 0..2 {
   let before=gpu.thread_submits();let mut batch_seen=0;let mut dir_max=0f64;let start=Instant::now();
   let output=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||pipe.process_gpu_resident_tile_f32_controlled(&values,w,h,spektrafilm_core::pipeline::TileContext{full_width:6144,full_height:8192,x,y},gpu,Some(&fields),||{if let Some(batch)=gpu.thread_resident_progress(){if batch.completed_batches>batch_seen{batch_seen=batch.completed_batches;if batch.stage.as_str()=="dir"{dir_max=dir_max.max(batch.batch_elapsed_ms);}eprintln!("OP71_PROBE_BATCH repeat={repeat} phase={} batch={} elapsedMs={}",batch.stage.as_str(),batch.completed_batches,batch.batch_elapsed_ms);}}true})));
   if let Some(f)=gpu.thread_resident_failure(){eprintln!("OP71_PROBE_FAILED phase={} elapsedMs={}",f.stage.as_str(),f.elapsed_ms);}
   let output=output.unwrap().expect("Required tile GPU output");assert_eq!((output.width,output.height),(w,h));assert!(output.data.iter().all(|v|v.is_finite()));assert!(gpu.is_healthy());assert!(gpu.thread_submits()>before);
   if repeat==0 {let mut out=File::create(&expected).unwrap();for row in output.data.chunks(w as usize*3){let bytes:Vec<u8>=row.iter().flat_map(|&v|(v as f64).to_le_bytes()).collect();out.write_all(&bytes).unwrap();}}
   else {let mut file=File::open(&expected).unwrap();let mut bytes=vec![0u8;w as usize*3*8];for row in output.data.chunks(w as usize*3){file.read_exact(&mut bytes).unwrap();for (v,b) in row.iter().zip(bytes.chunks_exact(8)){assert_eq!((*v as f64).to_bits(),f64::from_le_bytes(b.try_into().unwrap()).to_bits());}}}
   eprintln!("OP71_PROBE_PASS realGlobalField={real_fields} repeat={repeat} full=6144x8192 origin={x},{y} expanded={w}x{h} submits={} maxDirBatchMs={dir_max} elapsedSeconds={}",gpu.thread_submits()-before,start.elapsed().as_secs_f64());
  }
 }

}

#[cfg(test)]
mod capacity_boundary_tests {
    use super::*;
    #[test]
    fn conservative_budget_coefficients_remain_unchanged() {
        assert_eq!(FIXED_BYTES,96*1024*1024);assert_eq!(BAND_BYTES_PER_PIXEL,272);
    }
    #[test]
    fn retained_fields_exact_pixel_boundary_is_inclusive() {
        let fields=128*1024*1024-FIXED_BYTES-BAND_BYTES_PER_PIXEL;
        for plan in [tile_plan(1,1,40000,128,u64::MAX,fields).unwrap().estimated_bytes,
                     band_plan(1,1,40000,128,u64::MAX,fields).unwrap().estimated_bytes] {
            assert_eq!(plan,128*1024*1024);
        }
        assert_eq!(tile_plan(1,1,0,128,u64::MAX,fields+1).unwrap_err().code,"GPU_MEMORY_BUDGET");
        assert_eq!(band_plan(1,1,0,128,u64::MAX,fields+1).unwrap_err().code,"GPU_MEMORY_BUDGET");
    }
    #[test]
    fn binding_margin_requires_fourteen_bytes_for_one_rgb_pixel() {
        assert!(tile_plan(1,1,0,128,14,0).is_ok());
        assert!(band_plan(1,1,0,128,14,0).is_ok());
        assert_eq!(tile_plan(1,1,0,128,13,0).unwrap_err().code,"GPU_BINDING_LIMIT");
        assert_eq!(band_plan(1,1,0,128,13,0).unwrap_err().code,"GPU_BINDING_LIMIT");
    }
    #[test]
    fn overflow_and_reserve_exhaustion_never_admit() {
        for fields in [u64::MAX,u64::MAX-FIXED_BYTES+1,32*1024*1024,32*1024*1024+1] {
            assert_eq!(tile_plan(1,1,0,128,u64::MAX,fields).unwrap_err().code,"GPU_MEMORY_BUDGET");
            assert_eq!(band_plan(1,1,0,128,u64::MAX,fields).unwrap_err().code,"GPU_MEMORY_BUDGET");
        }
    }
    #[test]
    fn invalid_geometry_and_budget_are_not_capacity_failures() {
        for (w,h,b) in [(0,1,128),(1,0,128),(1,1,127),(1,1,513)] {
            assert_eq!(tile_plan(w,h,0,b,u64::MAX,0).unwrap_err().code,"INVALID_BUDGET");
            assert_eq!(band_plan(w,h,0,b,u64::MAX,0).unwrap_err().code,"INVALID_BUDGET");
        }
        assert_eq!(tile_plan(40001,1,0,128,u64::MAX,0).unwrap_err().code,"INVALID_BUDGET");
    }
}

#[cfg(test)] mod front_prepass_regression {
    use super::*;
    fn case_for(unbordered:bool)->(PathBuf,Pipeline) {
        let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let mut m=crate::mobile::MobileParams::default();m.mode="export".into();m.memory_budget_mi_b=512;
        m.film_stock="cinestill_800t".into();m.paper_stock="kodak_2383".into();
        m.diffusion_filter="black_pro_mist".into();m.diffusion_strength=0.5;
        if unbordered {m.film_gamma=0.7625;m.scan_sharpen_radius=0.699999988079071;}
        else{m.print_yellow=6.599998474121094;m.print_exposure_ev=-0.24000001;m.film_gamma=0.95;}
        let film=spektrafilm_core::profile::load_profile_by_name(&data,&m.film_stock).unwrap();
        let paper=spektrafilm_core::profile::load_profile_by_name(&data,&m.paper_stock).unwrap();
        let mut params=m.runtime_for_film(&film);
        params.camera.pixel_size_um_override=Some(35000./if unbordered{4096.}else{3840.});
        (data.clone(),Pipeline::new_with_spectral(film,paper,params,&data).unwrap())
    }
    #[test] fn main_progress_is_monotonic_across_split_hit_and_corrupt_replay() {
        for schedule in [vec![(1,5,50),(2,5,100),(3,5,20),(4,5,60),(5,5,100)],
            vec![(1,2,50),(2,2,100)],
            vec![(1,4,25),(2,4,50),(4,9,20),(5,9,50),(6,9,100),(7,9,30),(8,9,60),(9,9,100)]] {
            let mut events=Vec::new();let mut fraction=0;
            {let mut p=crate::streamed_progress::Reporter::new(|e|events.push(e));
             p.begin_stage(6,2,"gpu_tiled_chain");p.begin_work("gpu_tiled_chain");
             for(index,total,raw)in schedule{report_main_tile(&mut p,"gpu_tiled_chain",raw,100,index,total,&mut fraction);}
             p.end_work();p.begin_work("output");p.end_work();p.finish_stage();}
            assert!(events.windows(2).all(|w|w[0].stage_done<=w[1].stage_done));
            let last=events.last().unwrap();assert_eq!(last.stage_done,last.stage_total);assert_eq!(fraction,1_000_000);
        }
    }
    #[test] fn bordered_front_does_not_inherit_spatial_tiles() {
        let(_,pipe)=case_for(false);let(w,h)=(3347,4170);let fields=pipe.gpu_diffusion_working_bytes(w,h).unwrap();
        let halo=pipe.banded_halo_pixels(35000./3840.);
        let spatial=tile_plan(w,h,halo,512,128*1024*1024,fields).unwrap();
        let front=tile_plan(w,h,0,512,128*1024*1024,fields).unwrap();
        assert!(split_is_worthwhile(w,h,halo,spatial));
        assert_eq!((front.width,front.rows,tile_count(w,h,front)),(3347,397,11));
        assert!(front.estimated_bytes<=512*1024*1024);assert!(!split_is_worthwhile(w,h,halo,front));
    }
    #[test] fn main_split_does_not_require_full_plan_or_use_front_geometry() {
        let(_,pipe)=case_for(true);let(w,h)=(3072,4096);let halo=pipe.banded_halo_pixels(35000./4096.);
        let construction=pipe.gpu_diffusion_working_bytes(w,h).unwrap();assert_eq!(halo,612);assert_eq!(construction,67_191_264);
        let old=tile_plan(w,h,halo,512,128*1024*1024,construction);
        assert_eq!(old.as_ref().unwrap_err().code,"GPU_MEMORY_BUDGET");
        assert!(choose_main_split(w,h,halo,&old,None).unwrap());assert!(choose_main_split(w,h,halo,&old,Some(false)).is_err());
        let front=tile_plan(w,h,0,512,128*1024*1024,construction).unwrap();
        assert_eq!((front.width,front.rows,tile_count(w,h,front)),(3072,441,10));
        let d=pipe.gpu_diffusion_plans(w,h).0.unwrap();
        let retained=spektrafilm_core::pipeline::DiffusionScatteredFields{highlight_max_raw:Some(1.),enlarger:None,
            camera:Some(spektrafilm_core::pipeline::DiffusionScattered{disk:None,field:vec![0.;d.small_w as usize*d.small_h as usize*3],small_w:d.small_w,small_h:d.small_h,d:d.d,p_s:d.p_s,crop:None})}.retained_working_bytes().unwrap();
        let kernels=pipe.gpu_halation_working_bytes(w,h).unwrap();
        let full=tile_plan(w,h,halo,512,128*1024*1024,retained+kernels);
        assert!(choose_main_split(w,h,halo,&full,None).unwrap());
        let(ph,sh)=pipe.gpu_split_halo_pixels(35000./4096.);
        let prefix=tile_plan(w,h,ph,512,128*1024*1024,retained+kernels).unwrap();
        let suffix=tile_plan(w,h,sh,512,128*1024*1024,spektrafilm_core::pipeline::DiffusionScatteredFields::default().retained_working_bytes().unwrap()).unwrap();
        assert_eq!(tile_count(w,h,prefix),72);
        assert!(tile_count(w,h,suffix)<tile_count(w,h,prefix));
        for p in [front,prefix,suffix]{assert!(p.estimated_bytes<=512*1024*1024);}
        assert!(choose_main_split(w,h,halo,&tile_plan(0,h,halo,512,128*1024*1024,0),None).is_err());
    }
    #[test] #[cfg(feature="precision-f64")]
    fn complete_export_when_explicitly_enabled() {
        if std::env::var("FILMROOM_FRONT_PREPASS_LARGE").as_deref()!=Ok("1"){return;}
        let unbordered=std::env::var("FILMROOM_FRONT_TEST_CASE").as_deref()==Ok("unbordered");
        let(data,pipe)=case_for(unbordered);let(w,h)=if unbordered{(3072,4096)}else{(3347,4170)};
        let root=PathBuf::from(std::env::var_os("FILMROOM_FRONT_TEST_SCRATCH").expect("explicit disk-backed scratch required"));
        fs::create_dir_all(&root).unwrap();let input=root.join("source.rgb");let output=root.join("output.rgb");
        let mut file=File::create(&input).unwrap();
        for y in 0..h {let row:Vec<u8>=(0..w*3).flat_map(|i|(0.01f32+((i*13+y*17)%251)as f32/180.).to_le_bytes()).collect();file.write_all(&row).unwrap();}drop(file);
        let start=Instant::now();let mut last=String::new();let mut updates=0;let mut stage_done=0;
        let result=crate::streamed::export_file_checkpointed(&data,"cinestill_800t","kodak_2383",pipe.params.clone(),&input,&output,&root.join("scratch"),None,w,h,512,0.,true,
            ||start.elapsed().as_secs()>600,|e|{
                if e.display_stage==6{assert!(e.stage_done>=stage_done);stage_done=e.stage_done;}
                if e.phase=="gpu_diffusion_prepass"&&e.pass_updated{updates+=1;}
                let key=format!("{}:{}",e.phase,e.gpu.map_or(0,|g|g.tile_index));if key!=last{eprintln!("FRONT_EXPORT {} {}/{} elapsed={:.2}",key,e.done,e.total,start.elapsed().as_secs_f64());last=key;}
            }).unwrap();
        assert!(result.gpu.active,"must not silently test CPU fallback");assert!(updates>=75);
        let bytes=fs::read(&output).unwrap();assert_eq!(bytes.len(),w as usize*h as usize*12);
        assert!(bytes.chunks_exact(4).all(|b|f32::from_le_bytes(b.try_into().unwrap()).is_finite()));
        eprintln!("FRONT_EXPORT_COMPLETE case={} seconds={} submits={} updates={} stages={:?}",if unbordered{"unbordered"}else{"bordered"},start.elapsed().as_secs_f64(),result.gpu.gpu_batches,updates,result.stages);
    }
}

#[cfg(test)]
#[path = "gpu_export_pair.rs"]
mod paired;
