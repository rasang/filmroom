//! Owned, approximate GPU detail. Full-grid dependencies are resolved once;
//! visible output uses immutable global fields, composed halos and full-grid RNG.
//! This is not CPU exactness, full-resolution export, or an RGBA-upload shortcut.
use super::{CancellationToken, DetailConfig, DetailError, DetailPerformance, PregrainMetrics, Rect, ResourcePlan, CELL, MIB};
use spektrafilm_core::pipeline::{DiffusionScatteredFields, FrozenPipeline, Pipeline, TileContext};
use spektrafilm_gpu::{CheckedPreviewFields, PreviewOutput, wgpu_backend::WgpuBackend};
mod reuse;
pub(crate) mod strips;
mod print_field;
pub(crate) use print_field::camera_window;
pub(crate) use reuse::ReuseSlot;
#[cfg(unix)]
use std::os::unix::fs::FileExt;
#[cfg(not(unix))]
use std::io::{Read, Seek, SeekFrom};
use std::{collections::BTreeMap, fs::File,
    sync::{Mutex, atomic::{AtomicBool, AtomicU64, Ordering}}, time::Instant};

pub(super) const ORIGINAL_ALGORITHM: &str = "owned-detail-v4-original-export-optics-f32-gutter1";
pub(super) const ALGORITHM: &str = "owned-detail-v2-resident-f32-psf6-cap64-fir256-grain-rms-v1-pchip-v1";

pub(super) enum BuildFailure { Fallback(&'static str), Fatal(DetailError) }
impl From<DetailError> for BuildFailure {fn from(e: DetailError) -> Self {Self::Fatal(e)}}

/// Sticky process quarantine takes precedence over cancellation. Never allocate
/// a CPU fallback while an earlier command might still own driver resources.
pub(super) fn check_completion(cancel: &CancellationToken) -> Result<(), DetailError> {
    crate::mobile::gpu_completion_guard().map_err(|_| DetailError::GpuCompletionUncertain)?;
    cancel.check()
}
struct BatchSample { counts:[u64;8], times:[f64;8] }
impl BatchSample {
    fn begin(backend:&WgpuBackend)->Self {
        backend.take_preview_longest_ms();
        Self{counts:backend.thread_preview_counts(),times:backend.thread_preview_ms()}
    }
    fn finish(self,backend:&WgpuBackend)->super::DetailBatches {
        let counts=backend.thread_preview_counts();
        let times=backend.thread_preview_ms();
        super::DetailBatches {
            stage_counts:std::array::from_fn(|i|counts[i].saturating_sub(self.counts[i])),
            stage_wait_ms:std::array::from_fn(|i|(times[i]-self.times[i]).max(0.)),
            longest_wait_ms:backend.take_preview_longest_ms(),
        }
    }
}
impl DetailPerformance {
    fn record_log(&mut self,work:&crate::wide_preview::Work) {
        *self.film_log_blocks.get_or_insert(0)+=work.film_log_blocks;
        *self.film_log_pixels.get_or_insert(0)+=work.film_log_pixels;
        *self.film_log_hit_pixels.get_or_insert(0)+=work.film_log_hit_pixels;
        *self.scatter_pixels.get_or_insert(0)+=work.scatter_pixels;
        *self.box_pixels.get_or_insert(0)+=work.box_pixels;
        *self.reused_rows.get_or_insert(0)+=work.reused_rows;
        *self.box_hit_pixels.get_or_insert(0)+=work.box_hit_pixels;
        *self.box_evictions.get_or_insert(0)+=work.box_evictions;
        *self.film_log_evictions.get_or_insert(0)+=work.film_log_evictions;
        *self.continuation_hit_pixels.get_or_insert(0)+=work.continuation_hit_pixels;
        // Fixed partitions shared across all prefixes of this operation.
        self.box_cache_bytes=Some(work.box_cache_bytes);
        self.film_log_cache_bytes=Some(work.film_log_cache_bytes);
    }
}

struct CachedTile { values: Vec<f32>, touched: u64 }
#[derive(Default)]
struct Cache {
    // Coordinates alone would alias shifted patches with different extents.
    tiles: BTreeMap<Rect, CachedTile>,
    bytes: usize,
    clock: u64,
    input: Option<RetainedInput>,
    // Part of the execution reservation, separate from the CPU stage LRU.
    scratch: Option<spektrafilm_gpu::wgpu_backend::OriginalScratch>,
}

// This window belongs to one leased, immutable source and one serial worker. The
// Vec moves between the renderer and the cache. There is no second source copy.
struct SourceWindow { rect: Rect, values: Vec<f32> }
enum RetainedInput {
    Source(SourceWindow),
    Split(crate::wide_preview::Continuation),
}
impl RetainedInput {
    fn bytes(&self)->usize {
        match self {
            Self::Source(v)=>v.values.capacity()*4,
            Self::Split(v)=>v.bytes(),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum TilePhase { Proof, Fill }

impl Cache {
    fn input_bytes(&self) -> usize {
        self.input.as_ref().map_or(0, RetainedInput::bytes)
    }

    // Only two *logical* cores meeting at one exact seam qualify. Never use
    // gutter samples to cover a missing core or mix overlapping ownership.
    // The map is bounded by MAX_CACHE_ENTRIES and no assembly buffer is needed.
    fn adjacent_cores(&self, demand:Rect)->Option<[Rect;2]> {
        let right=demand.x+demand.w;
        let bottom=demand.y+demand.h;
        for &a in self.tiles.keys().filter(|a|a.x<=demand.x && a.y<=demand.y) {
            let x=a.x+a.w;
            let y=a.y+a.h;
            if demand.x<x && x<right && y>=bottom {
                if let Some(&b)=self.tiles.keys().find(|b|b.x==x && b.x+b.w>=right
                    && b.y<=demand.y && b.y+b.h>=bottom) {return Some([a,b]);}
            } else if demand.y<y && y<bottom && x>=right {
                if let Some(&b)=self.tiles.keys().find(|b|b.y==y && b.y+b.h>=bottom
                    && b.x<=demand.x && b.x+b.w>=right) {return Some([a,b]);}
            }
        }
        None
    }

    // A continuation can only use idle capacity, including across prefix
    // batches. Account for already prepared inputs by capacity until consumed.
    fn spare(&self,limit:usize,queued:usize,next:usize)->usize {
        limit.saturating_sub(self.bytes).saturating_sub(queued).saturating_sub(next)
    }
}

#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
struct MappedDetailSource {
    ptr: *mut libc::c_void,
    len: usize,
}

#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
unsafe impl Send for MappedDetailSource {}
#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
unsafe impl Sync for MappedDetailSource {}

#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
impl MappedDetailSource {
    fn try_map(file: &File, expected_bytes: u64) -> Option<Self> {
        use std::os::unix::io::AsRawFd;
        if expected_bytes == 0 || expected_bytes > isize::MAX as u64 || expected_bytes % 4 != 0 {
            return None;
        }
        if file.metadata().ok()?.len() != expected_bytes {
            return None;
        }
        let len = usize::try_from(expected_bytes).ok()?;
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
            return None;
        }
        if (ptr as usize) % std::mem::align_of::<f32>() != 0 {
            unsafe { libc::munmap(ptr, len) };
            return None;
        }
        Some(Self { ptr, len })
    }

    #[inline]
    fn as_f32(&self) -> &[f32] {
        unsafe { std::slice::from_raw_parts(self.ptr as *const f32, self.len / 4) }
    }
}

#[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
impl Drop for MappedDetailSource {
    fn drop(&mut self) {
        unsafe {
            let _ = libc::madvise(self.ptr, self.len, libc::MADV_DONTNEED);
            let _ = libc::munmap(self.ptr, self.len);
        }
    }
}

pub(super) struct GpuDetail {
    // Single-worker context. Keep the same inode across all prepass and ROI reads.
    // Drop the mapping before closing the file descriptor.
    #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
    mapped_source: Option<MappedDetailSource>,
    source: File,
    original_grid: bool,
    device_finish: bool,
    proof_key: (usize, usize),
    split: Option<Mutex<crate::wide_preview::Cache>>,
    print_front: Option<Box<FrozenPipeline>>,
    backend: &'static WgpuBackend,
    fields: CheckedPreviewFields<DiffusionScatteredFields>,
    source_stamp: Option<reuse::Stamp>,
    // Armed only after a validated complete scientific proof.
    reuse: Option<reuse::Lease>,
    width: usize, height: usize,
    core_width: usize, core_height: usize, halo: usize,
    expanded_width: usize, expanded_height: usize,
    expanded_pixel_limit: usize,
    cache_limit: usize,
    cache: Mutex<Cache>,
    failed: AtomicBool,
    completed_submits: AtomicU64,
    brightness: f64,
    pub pitch: f32,
    pub metered_ev: Option<f32>,
    pub metrics: PregrainMetrics,
    #[cfg(test)] streamed_bytes: u64,
    pub(super) performance: DetailPerformance,
}

/// A read-ahead hint only for a guaranteed contiguous continuation of
/// the original camera prepass. Never widen sparse/panning ROI reads.
#[cfg(any(target_os="android",target_os="linux"))]
fn camera_read_ahead(width:usize,height:usize,rect:Rect)->Option<(usize,usize)> {
    if rect.x!=0 || rect.w!=width || rect.y+rect.h>=height {return None;}
    let next=rect.y+rect.h;
    let length=((height-next).min(rect.h)*width*12).min(512*1024);
    (length>0).then_some((next*width*12,length))
}

fn read_rect(source: &File, full_width: usize, full_height: usize, rect: Rect,
             cancel: &CancellationToken) -> Result<Vec<f32>, DetailError> {
    fill_window_mapped(source, None, full_width, full_height, rect, None, cancel, false)
}

#[cfg(test)]
fn read_window(source: &File, full_width: usize, full_height: usize, rect: Rect,
               prior: Option<SourceWindow>, cancel: &CancellationToken) -> Result<Vec<f32>, DetailError> {
    fill_window_mapped(source, None, full_width, full_height, rect, prior, cancel, true)
}

#[allow(clippy::too_many_arguments)]
fn fill_window_mapped(source: &File, mapped: Option<&[f32]>, full_width: usize, full_height: usize, rect: Rect,
                      prior: Option<SourceWindow>, cancel: &CancellationToken, original: bool)
    -> Result<Vec<f32>, DetailError> {
    fill_checked_window(source, mapped, full_width, full_height, rect, prior, cancel, original)
        .map(spektrafilm_gpu::ExportInput::into_pixels)
}

#[allow(clippy::too_many_arguments)]
fn fill_checked_window(source: &File, mapped: Option<&[f32]>, full_width: usize, full_height: usize, rect: Rect,
    prior: Option<SourceWindow>, cancel: &CancellationToken, original: bool)
    -> Result<spektrafilm_gpu::ExportInput, DetailError> {
    use spektrafilm_gpu::ExportInput;
    let checked = |input: ExportInput| {
        check_completion(cancel)?;
        if !input.all_finite() {
            return Err(DetailError::Processing("GPU source is nonfinite".into()));
        }
        Ok(input)
    };
    check_completion(cancel)?;
    if !rect.valid(full_width, full_height) {
        return Err(DetailError::InvalidGeometry("GPU source rectangle".into()));
    }
    let len = rect.w.checked_mul(rect.h).and_then(|n|n.checked_mul(3))
        .ok_or_else(||DetailError::InvalidGeometry("GPU rectangle overflow".into()))?;
    let expected_bytes = full_width as u64 * full_height as u64 * 12;
    if source.metadata()?.len() != expected_bytes {
        return Err(DetailError::InvalidGeometry("GPU source length changed".into()));
    }
    let mapped = mapped.filter(|m| (m.len() as u64).checked_mul(4) == Some(expected_bytes));
    // A wider surrounding cell and a smaller center may have different
    // strides. Keep one working Vec. Delay truncation until all shared
    // pixels have moved, because their old rows may lie beyond the new end.
    let (mut values, previous) = match prior {
        Some(window) => (window.values, Some(window.rect)),
        None => (Vec::new(), None),
    };
    if len>values.len() {
        values.try_reserve_exact(len-values.len())
            .map_err(|_|DetailError::Processing("GPU source allocation failed".into()))?;
        values.resize(len,0.);
    }
    #[cfg(not(unix))]
    let mut file = source;
    let read = |position:u64, dst:&mut [f32]| -> Result<(),DetailError> {
        check_completion(cancel)?;
        if let Some(m) = mapped {
            let start = (position / 4) as usize;
            let src_slice = &m[start..start + dst.len()];
            dst.copy_from_slice(src_slice);
            return Ok(());
        }
        let bytes=bytemuck::cast_slice_mut(dst);
        #[cfg(unix)]
        source.read_exact_at(bytes,position)?;
        #[cfg(not(unix))]
        {file.seek(SeekFrom::Start(position))?; file.read_exact(bytes)?;}
        if cfg!(target_endian="big") {
            for sample in dst.iter_mut() {*sample=f32::from_bits(sample.to_bits().swap_bytes());}
        }
        Ok(())
    };
    #[cfg(not(unix))]
    let mut read=read;
    if rect.w==full_width && previous.is_none() {
        // Full-width camera strips are contiguous. Bound each read and its
        // finite check to 512 KiB before another opportunity for cancellation.
        let offset=(rect.y*full_width*12) as u64;
        let n = std::num::NonZeroUsize::new(128 * 1024).unwrap();
        return checked(ExportInput::try_fill_rows(values, n, |i, chunk| {
            read(offset + (i * n.get() * 4) as u64, chunk)
        })?);
    }
    let (mut left,mut right,mut top,mut bottom)=(rect.x,rect.x,rect.y,rect.y);
    if let Some(old)=previous {
        left=rect.x.max(old.x);
        right=(rect.x+rect.w).min(old.x+old.w);
        top=rect.y.max(old.y);
        bottom=(rect.y+rect.h).min(old.y+old.h);
        if left<right && top<bottom {
            // Both row sequences are disjoint and increase with y. A leftward
            // move cannot damage a later source row. Rightward moves in reverse
            // likewise cannot damage an earlier one, even where strides cross.
            for backwards in [false,true] {
                for i in 0..bottom-top {
                    let y=if backwards {bottom-1-i} else {top+i};
                    let src=((y-old.y)*old.w+left-old.x)*3;
                    let dst=((y-rect.y)*rect.w+left-rect.x)*3;
                    if (dst>src)!=backwards {continue;}
                    check_completion(cancel)?;
                    if src!=dst {values.copy_within(src..src+(right-left)*3,dst);}
                }
            }
        }
    }
    values.truncate(len);
    // Move overlap first. Only independent new rows go to the existing
    // preview workers. Positional reads share no cursor or mutable source.
    let stride = std::num::NonZeroUsize::new(rect.w * 3)
        .ok_or_else(||DetailError::InvalidGeometry("empty GPU row".into()))?;
    let fill = |i: usize, row: &mut [f32]| -> Result<(), DetailError> {
        let y=rect.y+i;
        let pos=((y*full_width+rect.x)*12) as u64;
        if left>=right || y<top || y>=bottom {
            read(pos,row)?;
        } else {
            if rect.x<left {read(pos,&mut row[..(left-rect.x)*3])?;}
            if right<rect.x+rect.w {
                let x=right-rect.x;
                read(pos+(x*12) as u64,&mut row[x*3..])?;
            }
        }
        Ok(())
    };
    #[cfg(unix)]
    if original && rect.w*rect.h>=512*1024 {
        return checked(ExportInput::try_fill_preview_rows(values, stride, fill)?);
    }
    #[cfg(not(unix))]
    let _ = original;
    checked(ExportInput::try_fill_rows(values, stride, fill)?)
}

/// Output and both persistent cache capacities stay outside the existing
/// 272 B/pixel + 96 MiB tile envelope. Unused CPU FFT cache stays reserved,
/// so a completed failed setup may retire before entering the CPU fallback.
fn execution_budget(config: &DetailConfig, plan: &ResourcePlan) -> Option<u32> {
    if !config.gpu_attempt || !plan.gpu_attempt || config.original_patch_only != plan.original_patch_only {return None;}
    let outside=super::gpu_output_bytes(config).checked_add(plan.stage_cache_bytes)?
        .checked_add(plan.spectrum_cache_bytes)?;
    let execution=plan.gpu_execution_budget_bytes;
    if execution%MIB!=0 || outside.checked_add(execution)?>plan.peak_reserved_bytes
        || plan.peak_reserved_bytes>config.memory_budget_bytes {return None;}
    u32::try_from(execution/MIB).ok().filter(|n|(128..=512).contains(n))
}

/// Select an intersecting canonical proof core without changing scientific geometry.
/// Validate independently of preflight so an invalid hint can never select out-of-grid data.
fn initial_cell(region:Option<Rect>,width:usize,height:usize,core_width:usize,core_height:usize)
    -> Result<(usize,usize),DetailError> {
    if width==0 || height==0 || core_width==0 || core_height==0 {
        return Err(DetailError::InvalidGeometry("GPU proof grid".into()));
    }
    match region {
        None=>Ok((0,0)),
        Some(r) if r.valid(width,height)=>Ok(((r.x+r.w/2)/core_width,(r.y+r.h/2)/core_height)),
        Some(_)=>Err(DetailError::InvalidGeometry("Initial region outside working grid".into())),
    }
}

/// Sample the late gesture exactly once. It selects a canonical proof
/// without changing the admitted core size or any optical parameters.
/// Move the planning rectangle as well, so a long pan during preparation
/// doesn't spend the rest of the session on a stale FilmLog lattice.
fn late_proof_cell(predicted:(usize,usize),view:Option<Rect>,full:[usize;2],core:[usize;2],
                   cancel:&CancellationToken,enabled:bool)->Result<((usize,usize),Option<Rect>),DetailError> {
    if enabled && let Some(point)=cancel.latest_proof_region(full[0],full[1]) {
        let key=initial_cell(Some(point),full[0],full[1],core[0],core[1])?;
        let aligned=if crate::preview_experiment::unified() {
            view.filter(|r|r.valid(full[0],full[1])).map(|r|Rect {
                x:point.x.saturating_sub(r.w/2).min(full[0]-r.w),
                y:point.y.saturating_sub(r.h/2).min(full[1]-r.h),
                ..r
            })
        } else {view};
        Ok((key,aligned))
    } else {
        Ok((predicted,view))
    }
}

const MAX_ORIGINAL_CELLS:usize=128;
const MAX_CACHE_ENTRIES:usize=256;

fn axis_count(start:usize,len:usize,step:usize)->usize {
    (start+len-1)/step-start/step+1
}
fn original_count(r:Rect,w:usize,h:usize)->usize {
    axis_count(r.x,r.w,w)*axis_count(r.y,r.h,h)
}

/// Compare complete first viewports, including their edge clipping, plus four
/// quarter-viewport pans. All arguments refer to a validated source rectangle.
fn original_cost(view:Rect,full:[usize;2],step:[usize;2],pad:usize)->(usize,usize,u64,u64) {
    let axis=|start:usize,len:usize,limit:usize,s:usize| {
        let n=axis_count(start,len,s);
        let extent=|i:usize| ((i+1)*s).saturating_add(pad).min(limit)-(i*s).saturating_sub(pad);
        let proof=extent((start+len/2)/s);
        let pans=axis_count(start.saturating_sub(len/4),len,s)
            +axis_count((start+len/4).min(limit-len),len,s);
        // Only an admissible view needs an exact sum. Avoid loops over
        // pathological near-zero cores even when considering the baseline.
        let work=if n>MAX_ORIGINAL_CELLS {u32::MAX as u64} else {
            (start/s..start/s+n).map(|i|extent(i) as u64).sum()
        };
        (n,pans,work,proof as u64)
    };
    let (nx,px,wx,bx)=axis(view.x,view.w,full[0],step[0]);
    let (ny,py,wy,by)=axis(view.y,view.h,full[1],step[1]);
    (nx*ny,px*ny+py*nx,wx*wy,bx*by)
}

/// Choose once at build, never re-grid a live session. The export planner
/// minimizes work for the whole source. A tight viewport often straddles an
/// extra row or column. Trade width for height within the very same expanded
/// area, preserving the full scientific halo and one display pixel per side.
pub(super) fn original_shape(view:Rect,full:[usize;2],base:[usize;2],halo:usize)->Option<[usize;2]> {
    let [w,h]=base;
    let pad=halo.checked_add(1)?;
    let border=pad.checked_mul(2)?;
    let mut best=base;
    if w>=48 && h>=48 && (w<512 || h<512) && w+border<=full[0] && h+border<=full[1] {
        let initial=original_cost(view,full,base,pad);
        let pixels=(w+border)*(h+border);
        let mut score=initial;
        // Sample the area frontier in both directions. A future arbitrary pan
        // keeps at least 98% of the old useful area. Require a strict reduction
        // in initial cells with no extra proof work, full view work or pan count.
        for transpose in [false,true] {
            let side=if transpose {h} else {w};
            for a in side*5/6..=(side*7/6).min(512) {
                let b=(pixels/(a+border)).saturating_sub(border).min(512);
                let next=if transpose {[b,a]} else {[a,b]};
                let [cw,ch]=next;
                if cw*ch*100<w*h*98 || cw.abs_diff(w)*6>w || ch.abs_diff(h)*6>h ||
                    cw+border>full[0] || ch+border>full[1] {continue;}
                let count=original_count(view,cw,ch);
                if count>=initial.0 || count>MAX_ORIGINAL_CELLS {continue;}
                let cost=original_cost(view,full,next,pad);
                if cost<score && cost.1<=initial.1 && cost.2<=initial.2 && cost.3<=initial.3 {
                    best=next;
                    score=cost;
                }
            }
        }
    }
    (original_count(view,best[0],best[1])<=MAX_ORIGINAL_CELLS).then_some(best)
}

/// Camera taps and the full small-plane blur do not overlap. During the
/// pointwise pass the only persistent full plane is either the accumulator
/// or the reduced target (24 bytes/pixel). The last scratch and upload are
/// dropped before finish and Gaussian blur. Charge the larger peak, not
/// the sum of a full RGB dispatch and a later blur.
pub(super) fn original_prepass(pipe:&Pipeline,[w,h]:[u32;2],budget:u32,binding:u64,work:u64)
    ->Option<crate::gpu_export::TilePlan> {
    let fixed=96u64*MIB as u64;
    let peak=fixed.checked_add(work)?;
    if peak>u64::from(budget)*MIB as u64 {return None;}
    let (cam,enl)=pipe.gpu_diffusion_plans(w,h);
    let (halo,live)=if crate::preview_experiment::v18() {
        let pixels=cam.as_ref().map_or(0,|p|u64::from(p.small_w)*u64::from(p.small_h));
        let live=pipe.gpu_halation_working_bytes(w,h)?.checked_add(pixels.checked_mul(24)?)?
            .checked_add(std::mem::size_of::<DiffusionScatteredFields>() as u64)?;
        if live>work {return None;}
        (0,live)
    } else {
        let halo=if enl.is_some() {pipe.gpu_preview_halo_pixels(pipe.params.camera.pixel_size_um_override?)} else {0};
        (halo,work)
    };
    let mut plan=crate::gpu_export::original_tile_plan(w,h,halo,budget,binding,live).ok()?;
    // Fewer submits need not mean a quicker first tile. For a single camera
    // scan keep the established, smaller upload when it still covers at least
    // half as many complete box rows. Only use aligned full-width strips here.
    // Two-pass highlights, odd edges and the print tap keep the phased plan.
    let glow=&pipe.params.film_render.halation;
    if live<work && enl.is_none() && w.max(h)>3072 && !plan.whole && plan.width==w
        && glow.boost_ev==0. && !glow.headroom_active()
        && let Some(d)=cam.as_ref().map(|p|p.d).filter(|d|(2..=32).contains(d))
        && w%d==0
        && let Ok(old)=crate::gpu_export::original_tile_plan(w,h,0,budget,binding,work)
        && old.width==w && old.rows>=d && old.rows<plan.rows
        && old.rows/d >= (plan.rows/d).div_ceil(2)
        && u64::from(w)*u64::from(old.rows/d*d)>=crate::gpu_export::ZOOM_DISPATCH_PIXELS/2
    {
        plan=old;
    }
    plan.estimated_bytes=plan.estimated_bytes.max(peak);
    Some(plan)
}

// A halo on its own cannot predict how much of a tile is left after
// charging a retained diffusion field. Count both display gutters, too.
// 256x256 cores cover a 4.5 Mi-pixel, 4096-per-axis viewport with at
// most 117 aligned cells even with worst-case partial rows and columns.
pub(super) fn prefer_split(halo:u32,tile:Option<&crate::gpu_export::TilePlan>)->bool {
    let Some(tile)=tile else {return true;};
    if tile.whole {return false;}
    halo>=395 || tile.width.min(tile.rows).saturating_sub(2)<256
}

impl Drop for GpuDetail {
    fn drop(&mut self) {
        let Some(lease)=self.reuse.take() else{return;};
        if self.failed.load(Ordering::Acquire) || !self.backend.is_healthy()
            || self.source_stamp.is_none() || self.source_stamp!=reuse::Stamp::read(&self.source){return;}
        if let Ok(cache)=self.cache.get_mut() {
            lease.park(self.fields.take(),std::mem::take(&mut cache.tiles));
        }
    }
}

impl GpuDetail {
    pub(super) fn build(pipe: &FrozenPipeline, source: File, config: &DetailConfig,
                        plan: &ResourcePlan, cancel: &CancellationToken,
                        slot: Option<std::sync::Arc<ReuseSlot>>) -> Result<Self, BuildFailure> {
        check_completion(cancel)?;
        // Never derive AE from the visible crop or fold it into the user's
        // compensation (which would alter print normalization/calibration).
        if pipe.params.camera.auto_exposure && pipe.params.camera.preview_metered_ev.is_none() {
            return Err(BuildFailure::Fallback("shared_preview_metering_required"));
        }
        let budget=execution_budget(config,plan).ok_or(BuildFailure::Fallback("gpu_detail_memory_budget"))?;
        let backend=crate::mobile::full_chain_gpu().filter(|g|g.is_healthy())
            .ok_or(BuildFailure::Fallback("gpu_unavailable"))?;
        check_completion(cancel)?;
        let started=Instant::now();
        let pitch=pipe.params.camera.pixel_size_um_override
            .ok_or(BuildFailure::Fallback("gpu_full_grid_pitch_required"))?;
        let mut halo=if config.original_grid {pipe.gpu_preview_halo_pixels(pitch)} else {pipe.banded_halo_pixels(pitch)};
        let (camera_plan,print_plan)=pipe.gpu_diffusion_plans(config.width,config.height);
        let serial_print=config.original_grid && crate::preview_experiment::v18() && print_plan.is_some();
        let print_front=serial_print.then(||{
            let mut front=(**pipe).clone();
            front.params.enlarger.diffusion_filter.active=false;
            Box::new(FrozenPipeline::new(front))
        });
        let psf=if config.original_grid {
            pipe.gpu_halation_working_bytes(config.width,config.height)
                .ok_or(BuildFailure::Fallback("gpu_global_field_budget"))?
        } else {0};
        let print_cost=if serial_print {
            let b=print_plan.as_ref().ok_or(BuildFailure::Fallback("gpu_global_field_budget"))?;
            Some(super::serial_print_bytes([config.width,config.height],camera_plan.as_ref().map(|a|a.d),b.d)
                .ok_or(BuildFailure::Fallback("gpu_global_field_budget"))?)
        } else {None};
        let field_bytes=if let Some((peak,_))=print_cost {
            peak.checked_add(psf)
        } else if config.original_grid && pipe.gpu_bounded_camera(config.width,config.height) {
            pipe.gpu_preview_diffusion_working_bytes(config.width,config.height)
        } else {
            pipe.gpu_diffusion_working_bytes(config.width,config.height)
        }.ok_or(BuildFailure::Fallback("gpu_global_field_budget"))?;
        let field_bytes=field_bytes.checked_add(std::mem::size_of::<DiffusionScatteredFields>() as u64)
            .ok_or(BuildFailure::Fallback("gpu_global_field_budget"))?;
        let binding=backend.max_storage_buffer_binding_size();
        let admit = |radius, bytes| {
            let planner=if config.original_grid {crate::gpu_export::original_tile_plan} else {crate::gpu_export::tile_plan};
            planner(config.width, config.height, radius, budget, binding, bytes)
                .map_err(|_|BuildFailure::Fallback("gpu_detail_halo_or_binding_budget"))
        };
        // The front/maximum pass is pointwise. Only the print diffusion tap
        // needs composed halos. Its construction scratch drops before the
        // main pass, which still pays for every retained field and PSF.
        let mut split=None;
        let mut endpoints = crate::gpu_export::OriginalEndpoints::default();
        let (prepass, tile, main_bytes)=if config.original_grid {
            let print=print_plan.is_some();
            let prepass=original_prepass(pipe,[config.width,config.height],budget,binding,field_bytes)
                .ok_or(BuildFailure::Fallback("gpu_detail_halo_or_binding_budget"))?;
            let main=print_cost.map_or_else(||pipe.gpu_diffusion_retained_bytes(config.width,config.height),|(_,live)|live.checked_add(psf))
                .and_then(|n|n.checked_add(std::mem::size_of::<DiffusionScatteredFields>() as u64))
                .filter(|&n|n<=field_bytes).ok_or(BuildFailure::Fallback("gpu_global_field_budget"))?;
            // Preserve the ordinary single-pass proof and pan path. A
            // large support otherwise consumes the entire first dispatch,
            // or leaves so few core pixels that a viewport exceeds 128 cells.
            let single=admit(halo,main);
            endpoints = crate::gpu_export::original_endpoints(pipe, config.width, config.height, pitch,
                (config.memory_budget_bytes / MIB).min(512) as u32, binding, main);
            let staged=if (!print || serial_print)
                && (endpoints.physical_log || prefer_split(halo,single.as_ref().ok())) {
                crate::wide_preview::original_plan(print_front.as_deref().unwrap_or(pipe),[config.width,config.height],budget,binding,main)
            } else {None};
            let plan=if let Some(plan)=staged {
                halo=pipe.gpu_preview_split_halos(pitch).1;
                let mut cache = crate::wide_preview::Cache::new(budget,main);
                cache.export_log = endpoints.physical_log;
                split=Some(Mutex::new(cache));
                plan
            } else {single?};
            (prepass,plan,main)
        } else {
            let tile=admit(halo,field_bytes)?;
            (tile,tile,field_bytes)
        };
        // Canonical bounded cells, not independently rescaled/metered crops.
        // Smaller cores cannot exceed the planner's expanded allocations.
        // Reserve the display gutter *inside* the admitted core. Keep the
        // scientific halo outside this payload and never enlarge a GPU dispatch.
        let axis=|limit:u32,full:u32| {
            if !config.original_grid {return Ok(limit.min(CELL as u32));}
            if limit==full && full<=512 {return Ok(full);}
            limit.checked_sub(2).filter(|n|*n>0).map(|n|n.min(512))
                .ok_or(BuildFailure::Fallback("gpu_detail_display_gutter_budget"))
        };
        let core_width=axis(tile.width,config.width)?;
        let core_height=axis(tile.rows,config.height)?;
        let full=[config.width as usize,config.height as usize];
        let (core_width,core_height,expanded_width,expanded_height)=if config.original_grid {
            let view=config.initial_region.filter(|r|r.valid(full[0],full[1]))
                .ok_or(BuildFailure::Fallback("gpu_detail_initial_region"))?;
            let [cw,ch]=original_shape(view,full,[core_width as usize,core_height as usize],halo as usize)
                .ok_or(BuildFailure::Fallback("gpu_detail_cell_count_budget"))?;
            let border=(halo as usize+1)*2;
            let ew=(cw+border).min(full[0]);
            let eh=(ch+border).min(full[1]);
            if ew*eh>tile.expanded_width as usize*tile.expanded_rows as usize {
                return Err(BuildFailure::Fallback("gpu_detail_display_gutter_budget"));
            }
            (cw as u32,ch as u32,ew,eh)
        } else {(core_width,core_height,tile.expanded_width as usize,tile.expanded_rows as usize)};
        let key=initial_cell(config.initial_region,full[0],full[1],core_width as usize,core_height as usize)?;
        let before=backend.thread_submits();
        let build_batches=BatchSample::begin(backend);
        let fields_started=Instant::now();
        let mut read_error=None;
        let mut bytes_read=0;
        let limit = u64::from(prepass.expanded_width) * u64::from(prepass.expanded_rows);
        let source_stamp=if config.original_grid {reuse::Stamp::read(&source)} else {None};
        let (lease,mut incoming)=slot.and_then(|s| {
            let keys=reuse::Keys::new(config,pipe,source_stamp?,s.assets(config)?,[prepass.width,prepass.rows],
                limit,[core_width as usize,core_height as usize,halo as usize],
                backend.adapter_name(),binding)?;
            s.take(keys,plan.stage_cache_bytes)
        }).map_or_else(||(None,reuse::Incoming::default()),|(lease,found)|(Some(lease),found));
        let read = |x:u32,y:u32,w:u32,h:u32| {
            if config.original_grid && u64::from(w)*u64::from(h) > (if serial_print {crate::gpu_export::ZOOM_DISPATCH_PIXELS} else {limit}) { return None; }
            match read_rect(&source,config.width as usize,config.height as usize,
                Rect{x:x as usize,y:y as usize,w:w as usize,h:h as usize},cancel) {
                Ok(v)=>{
                    // Hint at most one prefix while the GPU consumes this
                    // strip. No extra user-space buffer or in-flight reader,
                    // no correctness dependency on kernel support.
                    #[cfg(any(target_os="android",target_os="linux"))]
                    if config.original_grid && check_completion(cancel).is_ok() {
                        use std::os::fd::AsRawFd;
                        let r=Rect{x:x as usize,y:y as usize,w:w as usize,h:h as usize};
                        if let Some((pos,len))=camera_read_ahead(config.width as usize,config.height as usize,r) {
                            // SAFETY: a borrowed live descriptor, no pointer or ownership transfer.
                            unsafe {libc::posix_fadvise(source.as_raw_fd(),pos as _,len as _,libc::POSIX_FADV_WILLNEED);}
                        }
                    }
                    bytes_read+=v.len() as u64*4;
                    Some(v)
                }, Err(e)=>{read_error=Some(e);None}
            }
        };
        let field_hit=incoming.fields.is_some();
        let front_hit=incoming.front.is_some();
        let mut streamed_bytes=0;
        let fields = if let Some(fields)=incoming.fields.take() {
            Some(fields)
        } else if let Some(small)=incoming.front.take() {
            let (camera,print)=pipe.gpu_diffusion_plans(config.width,config.height);
            let result=camera.filter(|p|print.is_none() && p.small_w==small.width && p.small_h==small.height)
                .and_then(|plan|{
                    let check = || check_completion(cancel).is_ok();
                    let field = if endpoints.resident {
                        spektrafilm_model::diffusion::blur_resident_field(backend,&small,&plan,check,||{})?
                    } else {
                        spektrafilm_model::diffusion::preview_camera::blur(
                            config.width.max(config.height),backend,&small,&plan,check,||{})?
                    };
                    Some(DiffusionScatteredFields{camera:Some(spektrafilm_core::pipeline::DiffusionScattered{
                        disk:None,field,small_w:plan.small_w,small_h:plan.small_h,d:plan.d,p_s:plan.p_s,crop:None,
                    }),highlight_max_raw:incoming.maximum,..Default::default()})
                });
            if let Some(owner)=&lease {owner.capture_front(small);}
            result
        } else if let Some(front)=print_front.as_deref() {
            print_field::build(pipe,front,backend,[config.width,config.height],prepass,tile,
                halo,split.is_some(),budget,main_bytes,endpoints.resident,read,||check_completion(cancel).is_ok())
        } else if config.original_grid {
            let size=[config.width,config.height];
            let (camera,print)=pipe.gpu_diffusion_plans(config.width,config.height);
            let h=&pipe.params.film_render.halation;
            let highlight=h.boost_ev!=0. || h.headroom_active();
            let exact_large = crate::preview_experiment::v18() && camera.as_ref().is_some_and(|p|
                (33..=1024).contains(&p.d) && p.d <= prepass.rows && p.d <= prepass.width
                    && (prepass.width == config.width || prepass.width % p.d == 0));
            let optimized=crate::preview_experiment::fields() && (highlight || exact_large) && print.is_none();
            let camera_scan=exact_large || camera.as_ref().is_some_and(|p|(2..=32).contains(&p.d));
            let maximum_scan=optimized && highlight && incoming.maximum.is_none()
                && config.width.max(config.height)>=1024
                && config.params.film_stock!="none" && config.params.paper_stock!="none";
            let scans=if config.original_patch_only && prepass.width==config.width && prepass.rows<config.height
                && (!highlight || optimized) && print.is_none() && (camera_scan || maximum_scan)
                && strips::admitted(plan.stage_cache_bytes,incoming.tiles.is_empty(),limit)
                && std::thread::available_parallelism().is_ok_and(|n|n.get()>=4)
            {
                if maximum_scan && camera_scan {strips::Scans::MaximumThenCamera}
                else {strips::Scans::Once}
            } else {strips::Scans::Disabled};
            let (result,bytes)=strips::with_gpu_reader(scans,&source,size,limit,cancel,backend,
                |provider|{
                    let capture=|small|if let Some(owner)=&lease {owner.capture_front(small);};
                    let check=||check_completion(cancel).is_ok();
                    let grid=[prepass.width,prepass.rows];
                    if endpoints.resident || (optimized && crate::preview_experiment::v18()) {
                        use spektrafilm_core::pipeline::OriginalDiffusion;
                        let mode = if endpoints.resident { OriginalDiffusion::Resident } else { OriginalDiffusion::Tiled };
                        pipe.original_camera_fields(size,grid,limit,read,check,backend,capture,provider,incoming.maximum,mode)
                    } else if optimized {
                        pipe.diffusion_scattered_fields_gpu_preview_streamed_optimized(size,grid,limit,read,
                            check,backend,capture,provider,incoming.maximum)
                    } else {
                        pipe.diffusion_scattered_fields_gpu_preview_streamed(size,grid,limit,read,
                            check,backend,capture,provider)
                    }
                })?;
            streamed_bytes=bytes;
            result
        } else {
            pipe.diffusion_scattered_fields_gpu_tiled_controlled(config.width,config.height,
                core_width,core_height,read,||check_completion(cancel).is_ok(),backend)
        };
        bytes_read+=streamed_bytes;
        check_completion(cancel)?;
        if let Some(e)=read_error {return Err(e.into());}
        let fields=fields.ok_or(BuildFailure::Fallback("gpu_global_field_execution_failed"))?;
        // Check actual Vec capacities and retained GPU upload/crop accounting,
        // not just dimensions. Failure drops fields before CPU work can begin.
        let retained=if let Some((_,live))=print_cost {
            // The planned render peak includes both cropped device windows.
            print_field::check_layout(pipe,[config.width,config.height],&fields,true)
                .and_then(|_|live.checked_add(std::mem::size_of::<DiffusionScatteredFields>() as u64))
        } else {fields.retained_working_bytes()}
            .ok_or(BuildFailure::Fallback("gpu_global_field_budget"))?;
        if retained.checked_add(psf).is_none_or(|bytes|bytes>main_bytes) {
            return Err(BuildFailure::Fallback("gpu_global_field_capacity_exceeded"));
        }
        let fields=CheckedPreviewFields::new(fields,|f|f.camera.as_ref()
                .filter(|cam|cam.disk.is_none()).map(|cam|&cam.field))
            .and_then(|checked|checked.with_print(|f|f.enlarger.as_ref().filter(|p|p.disk.is_none()).map(|p|&p.field)))
            .ok_or(BuildFailure::Fallback("gpu_global_field_execution_failed"))?;
        if let Some(stamp)=source_stamp {stamp.check(&source)?;}
        let global_fields_ms=fields_started.elapsed().as_secs_f64()*1000.;
        #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
        let mapped_source = MappedDetailSource::try_map(&source, u64::from(config.width) * u64::from(config.height) * 12);
        let mut ctx=Self {
            source,
            #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
            mapped_source,
            device_finish: endpoints.device_gamut,
            original_grid:config.original_grid, proof_key:key, backend, fields, print_front:if split.is_some() {print_front} else {None}, split, source_stamp, reuse:None,
            width:config.width as usize,height:config.height as usize,
            core_width:core_width as usize,core_height:core_height as usize,halo:halo as usize,
            expanded_width,expanded_height,expanded_pixel_limit:expanded_width*expanded_height,
            cache_limit:plan.stage_cache_bytes,cache:Mutex::new(Cache::default()),
            #[cfg(test)] streamed_bytes,
            performance:DetailPerformance{global_fields_ms:Some(global_fields_ms),
                camera_field_hits:lease.as_ref().map(|_|u64::from(field_hit)),
                camera_front_hits:lease.as_ref().map(|_|u64::from(front_hit)),
                maximum_hits:lease.as_ref().map(|_|u64::from(incoming.maximum.is_some() && !field_hit)),
                ..Default::default()},
            failed:AtomicBool::new(false),completed_submits:AtomicU64::new(backend.thread_submits().saturating_sub(before)),
            brightness:2f64.powf(config.params.brightness_ev),pitch,
            metered_ev:if pipe.params.camera.auto_exposure {pipe.params.camera.preview_metered_ev} else {None},
            metrics:PregrainMetrics{elapsed_ms:0.,peak_logical_scratch_bytes:config.width as u64*config.height as u64*12,
                spatial_peak_buffer_bytes:tile.estimated_bytes.max(prepass.estimated_bytes),spatial_bytes_read:bytes_read,spatial_bytes_written:0},
        };
        // Confirm a complete real scientific chain before publishing this
        // backend/algorithm identity. Availability or a prepass submit is not proof.
        let (key,view)=late_proof_cell(key,config.initial_region,full,[ctx.core_width,ctx.core_height],cancel,
            config.original_grid && crate::preview_experiment::scheduling())?;
        ctx.proof_key=key;
        if let Some(split)=&mut ctx.split && let Some(view)=view {
            // Estimate only the work of actual display cells, including
            // their gutters and suffix support. A later pan does not change
            // the chosen lattice or invalidate any cached rectangle.
            let x=view.x/ctx.core_width*ctx.core_width;
            let y=view.y/ctx.core_height*ctx.core_height;
            let w=((view.x+view.w).div_ceil(ctx.core_width)*ctx.core_width).min(ctx.width)-x;
            let h=((view.y+view.h).div_ceil(ctx.core_height)*ctx.core_height).min(ctx.height)-y;
            let r=Rect{x,y,w,h}.expand(ctx.halo+1,ctx.width,ctx.height);
            split.get_mut().map_err(|_|DetailError::GpuExecutionFailed)?
                .set_visible([r.x as u32,r.y as u32,r.w as u32,r.h as u32]);
        }
        let proof=ctx.core(key.0,key.1);
        let core=ctx.payload(proof);
        let proof_started=Instant::now();
        let pixels=expanded_width*expanded_height;
        let scope=(config.original_grid && ctx.split.is_none()).then(||backend.original_tile_scope(1,pixels,None));
        let mut window=None;
        let mut split_scratch=None;
        let mut proof_work=DetailPerformance::default();
        let restored_bytes=incoming.tiles.values().map(|v|v.values.capacity()*4).sum();
        let room=ctx.cache_limit.saturating_sub(restored_bytes);
        let proof_session=pipe.export_session();
        let (values,can_expand)=match ctx.render_one(pipe,&proof_session,core,TilePhase::Proof,cancel,&mut proof_work,&mut window,&mut split_scratch,room) {
            Ok(v)=>v,
            Err(DetailError::Cancelled)=>return Err(BuildFailure::Fatal(DetailError::Cancelled)),
            Err(DetailError::GpuCompletionUncertain)=>return Err(BuildFailure::Fatal(DetailError::GpuCompletionUncertain)),
            Err(_)=>return Err(BuildFailure::Fallback("gpu_detail_chain_execution_failed")),
        };
        // Only a successful small original proof can enable larger surrounding
        // patches. Keep the prepass, proof and first displayed patch small.
        // The export optical model uses a 4x grid above this first-bounce
        // threshold. Other stocks, physical PSFs and long chains stay capped.
        let h=&pipe.params.film_render.halation;
        let sigma=h.halation_first_sigma_um.iter().sum::<f64>()/3.*h.halation_spatial_scale/pitch as f64;
        if can_expand && ctx.split.is_none() && config.original_grid && !h.back_reflection && h.active
            && h.halation_amount>0. && (1..=3).contains(&h.halation_n_bounces)
            && sigma>=12. && (240..=400).contains(&halo)
            && let Some((limit,bytes))=crate::gpu_export::original_patch_budget(budget,binding,main_bytes) {
            ctx.expanded_pixel_limit=limit;
            ctx.metrics.spatial_peak_buffer_bytes=ctx.metrics.spatial_peak_buffer_bytes.max(bytes);
        }
        if ctx.completed_submits()==0 {return Err(BuildFailure::Fallback("gpu_no_confirmed_scientific_submits"));}
        {let mut cache=ctx.cache.lock().map_err(|_|DetailError::Processing("GPU cache lock".into()))?;
         // Always keep the freshly confirmed proof, even when there is a
         // brightness hit on all surrounding cores. Never borrow stale GPU handles.
         incoming.tiles.remove(&proof);
         cache.tiles=incoming.tiles;
         cache.clock=cache.tiles.values().map(|v|v.touched).max().unwrap_or(0);
         cache.bytes=cache.tiles.values().map(|v|v.values.capacity()*4).sum();
         let room=ctx.cache_limit.saturating_sub(cache.bytes);
         cache.input=window.filter(|w|w.bytes()+values.capacity()*4<=room);
         cache.scratch=scope.and_then(|s|backend.finish_original_tiles(s,pixels)).or(split_scratch);
         ctx.insert(&mut cache,proof,values);}
        ctx.performance.film_log_blocks=proof_work.film_log_blocks;
        ctx.performance.film_log_pixels=proof_work.film_log_pixels;
        ctx.performance.film_log_hit_pixels=proof_work.film_log_hit_pixels;
        ctx.performance.scatter_pixels=proof_work.scatter_pixels;
        ctx.performance.box_pixels=proof_work.box_pixels;
        ctx.performance.reused_rows=proof_work.reused_rows;
        ctx.performance.box_hit_pixels=proof_work.box_hit_pixels;
        ctx.performance.box_evictions=proof_work.box_evictions;
        ctx.performance.film_log_evictions=proof_work.film_log_evictions;
        ctx.performance.continuation_hit_pixels=proof_work.continuation_hit_pixels;
        ctx.performance.box_cache_bytes=proof_work.box_cache_bytes;
        ctx.performance.film_log_cache_bytes=proof_work.film_log_cache_bytes;
        ctx.performance.proof_tile_ms=Some(proof_started.elapsed().as_secs_f64()*1000.);
        ctx.performance.gpu_submit_delta=Some(backend.thread_submits().saturating_sub(before));
        if config.original_grid {ctx.performance.batches=Some(build_batches.finish(backend));}
        if lease.is_some() {
            ctx.performance.linear_tiles_restored=ctx.cache.lock().ok().map(|c|c.tiles.len().saturating_sub(1) as u64);
        }
        ctx.metrics.elapsed_ms=started.elapsed().as_secs_f64()*1000.;
        check_completion(cancel)?;
        if let Some(stamp)=source_stamp {stamp.check(&ctx.source)?;}
        ctx.reuse=lease;
        Ok(ctx)
    }
    pub(super) fn completed_submits(&self) -> u64 {self.completed_submits.load(Ordering::Acquire)}
    fn core(&self,x:usize,y:usize)->Rect {let x=x*self.core_width;let y=y*self.core_height;
        Rect{x,y,w:self.core_width.min(self.width-x),h:self.core_height.min(self.height-y)}}
    fn payload(&self,core:Rect)->Rect {
        if self.original_grid {core.expand(1,self.width,self.height)} else {core}
    }
    pub(super) fn original_grid(&self)->Option<super::OriginalGrid> {
        self.original_grid.then(||super::OriginalGrid {
            core_width:self.core_width,core_height:self.core_height,halo:self.halo,
            proof_rect:self.core(self.proof_key.0,self.proof_key.1),
            flexible_patch:true,expanded_pixel_limit:self.expanded_pixel_limit,
        })
    }
    fn insert(&self,cache:&mut Cache,key:Rect,values:Vec<f32>) {
        let bytes=values.capacity()*4;
        if bytes>self.cache_limit {return;}
        if bytes+cache.input_bytes()>self.cache_limit {cache.input=None;}
        let limit=self.cache_limit-cache.input_bytes();
        while cache.bytes+bytes>limit || (self.original_grid && cache.tiles.len()>=MAX_CACHE_ENTRIES) {
            let Some(old)=cache.tiles.iter().min_by_key(|(_,v)|v.touched).map(|(k,_)|*k) else {break};
            if let Some(v)=cache.tiles.remove(&old) {cache.bytes-=v.values.capacity()*4;}
        }
        if let Some(old)=cache.tiles.remove(&key) {cache.bytes-=old.values.capacity()*4;}
        cache.clock=cache.clock.wrapping_add(1);
        cache.bytes+=bytes;
        cache.tiles.insert(key,CachedTile{values,touched:cache.clock});
    }
    #[allow(clippy::too_many_arguments)]
    fn render_split_prefix(&self,pipe:&FrozenPipeline,outer:Rect,phase:TilePhase,
                           cancel:&CancellationToken,performance:&mut DetailPerformance,
                           window:&mut Option<RetainedInput>,available:usize,
                           scratch:&mut Option<spektrafilm_gpu::wgpu_backend::OriginalScratch>)->Result<Vec<f32>,DetailError> {
        check_completion(cancel)?;
        if self.failed.load(Ordering::Acquire) {return Err(DetailError::GpuExecutionFailed);}
        let within_axes=outer.w<=self.expanded_width && outer.h<=self.expanded_height;
        if !within_axes && !(self.original_grid && self.patch_fits(outer)) {
            return Err(DetailError::GpuExecutionFailed);
        }
        let state=self.split.as_ref().ok_or(DetailError::GpuExecutionFailed)?;
        let prefix_started=Instant::now();
        let before=self.backend.thread_submits();
        let mut read_ms=0.;
        let rect=|r:Rect|[r.x as u32,r.y as u32,r.w as u32,r.h as u32];
        let full=[self.width as u32,self.height as u32];
        let mut log=state.try_lock().map_err(|_|DetailError::GpuExecutionFailed)?;
        let mut error=None;
        let mut continuation=match window.take() {
            Some(RetainedInput::Split(v))=>Some(v),
            _=>None,
        };
        let input=std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            self.backend.with_original_prefix(scratch, self.expanded_pixel_limit, ||
                log.region(self.print_front.as_deref().unwrap_or(pipe),self.backend,&self.fields,full,rect(outer),&mut continuation,&mut |[x,y,w,h],prior|{
                let started=Instant::now();
                let cell=Rect{x:x as usize,y:y as usize,w:w as usize,h:h as usize};
                let reuse=prior.map(|([x,y,w,h],values)| SourceWindow {
                    rect:Rect{x:x as usize,y:y as usize,w:w as usize,h:h as usize},values,
                });
                let data=fill_window_mapped(&self.source,self.mapped_slice(),self.width,self.height,cell,reuse,cancel,
                    phase==TilePhase::Fill && crate::preview_experiment::unified());
                read_ms+=started.elapsed().as_secs_f64()*1000.;
                data.map_err(|e|error=Some(e)).ok()
            },&mut ||check_completion(cancel).is_ok()))
        }));
        check_completion(cancel)?;
        if let Some(e)=error {return Err(e);}
        let submits=self.backend.thread_submits().saturating_sub(before);
        match input {
            Ok(Some(v))=>{
                *window=continuation.filter(|c|c.bytes()<=available.min(self.cache_limit/2))
                    .map(RetainedInput::Split);
                *performance.source_read_ms.get_or_insert(0.)+=read_ms;
                *performance.chain_ms.get_or_insert(0.)+=(prefix_started.elapsed().as_secs_f64()*1000.-read_ms).max(0.);
                self.completed_submits.fetch_add(submits,Ordering::AcqRel);
                performance.record_log(&log.work);
                Ok(v)
            },
            _=>{ self.failed.store(true,Ordering::Release); Err(DetailError::GpuExecutionFailed) }
        }
    }
    #[inline]
    fn mapped_slice(&self) -> Option<&[f32]> {
        #[cfg(all(unix, not(feature = "resource-audit"), target_endian = "little"))]
        { self.mapped_source.as_ref().map(MappedDetailSource::as_f32) }
        #[cfg(not(all(unix, not(feature = "resource-audit"), target_endian = "little")))]
        { None }
    }
    #[allow(clippy::too_many_arguments)]
    fn render_split_suffix(&self,session:&spektrafilm_core::pipeline::ExportSession<'_>,
                           core:Rect,outer:Rect,phase:TilePhase,input:&spektrafilm_gpu::ExportInput,
                           cancel:&CancellationToken,performance:&mut DetailPerformance)->Result<Vec<f32>,DetailError> {
        check_completion(cancel)?;
        if self.failed.load(Ordering::Acquire) {return Err(DetailError::GpuExecutionFailed);}
        let chain_started=Instant::now();
        let before=self.backend.thread_submits();
        let rect=|r:Rect|[r.x as u32,r.y as u32,r.w as u32,r.h as u32];
        let full=[self.width as u32,self.height as u32];
        let mut values=Vec::with_capacity(core.w*core.h*3);
        let attempt=std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            values.resize(core.w*core.h*3,0.);
            let proof = phase == TilePhase::Proof;
            let patch = !proof && outer.w*outer.h > crate::gpu_export::ZOOM_DISPATCH_PIXELS as usize;
            let mut tile = PreviewOutput::for_checked_region(
                input, full, rect(outer), rect(core), &mut values, proof, patch)?;
            if self.device_finish {tile.use_device_finish();} else {tile.finish_at_display();}
            if let Some(field)=self.fields.print_field() {tile.set_print_field(field);}
            session.preview_from_log_into(&mut tile,self.backend,self.fields.enlarger.is_some().then_some(&*self.fields),
                ||check_completion(cancel).is_ok())?;
            Some(())
        }));
        check_completion(cancel)?;
        let submits=self.backend.thread_submits().saturating_sub(before);
        if !matches!(attempt,Ok(Some(()))) || submits==0 {
            self.failed.store(true,Ordering::Release);
            return Err(DetailError::GpuExecutionFailed);
        }
        *performance.chain_ms.get_or_insert(0.)+=chain_started.elapsed().as_secs_f64()*1000.;
        self.completed_submits.fetch_add(submits,Ordering::AcqRel);
        Ok(values)
    }
    #[allow(clippy::too_many_arguments)]
    fn render_one(&self,pipe:&FrozenPipeline,session:&spektrafilm_core::pipeline::ExportSession<'_>,
                  core:Rect,phase:TilePhase,
                  cancel:&CancellationToken,performance:&mut DetailPerformance,
                  window:&mut Option<RetainedInput>,
                  scratch:&mut Option<spektrafilm_gpu::wgpu_backend::OriginalScratch>,
                  available:usize)->Result<(Vec<f32>,bool),DetailError> {
        check_completion(cancel)?;
        if self.failed.load(Ordering::Acquire) {return Err(DetailError::GpuExecutionFailed);}
        let outer=core.expand(self.halo,self.width,self.height);
        let within_axes=outer.w<=self.expanded_width && outer.h<=self.expanded_height;
        if !within_axes && !(self.original_grid && self.patch_fits(outer)) {
            return Err(DetailError::GpuExecutionFailed);
        }
        let chain_started=Instant::now();
        let before=self.backend.thread_submits();
        let mut read_ms=0.;
        let rect=|r:Rect|[r.x as u32,r.y as u32,r.w as u32,r.h as u32];
        let full=[self.width as u32,self.height as u32];
        let input=if let Some(state)=&self.split {
            let mut log=state.try_lock().map_err(|_|DetailError::GpuExecutionFailed)?;
            let mut error=None;
            let mut continuation=match window.take() {
                Some(RetainedInput::Split(v))=>Some(v),
                _=>None,
            };
            let input=std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                self.backend.with_original_prefix(scratch, self.expanded_pixel_limit, ||
                log.region(self.print_front.as_deref().unwrap_or(pipe),self.backend,&self.fields,full,rect(outer),&mut continuation,&mut |[x,y,w,h],prior|{
                    let started=Instant::now();
                    let cell=Rect{x:x as usize,y:y as usize,w:w as usize,h:h as usize};
                    let reuse=prior.map(|([x,y,w,h],values)| SourceWindow {
                        rect:Rect{x:x as usize,y:y as usize,w:w as usize,h:h as usize},values,
                    });
                    // No worker contention during proof. The fill may use
                    // the same bounded row workers as a single-pass pan.
                    let data=fill_window_mapped(&self.source,self.mapped_slice(),self.width,self.height,cell,reuse,cancel,
                        phase==TilePhase::Fill && crate::preview_experiment::unified());
                    read_ms+=started.elapsed().as_secs_f64()*1000.;
                    data.map_err(|e|error=Some(e)).ok()
                },&mut ||check_completion(cancel).is_ok()))
            }));
            check_completion(cancel)?;
            if let Some(e)=error {return Err(e);}
            match input {
                Ok(Some(v))=>{
                    // Only hold the last input when the stage has room through
                    // the suffix. Never evict a ready tile to retain a raw halo.
                    *window=continuation.filter(|c|c.bytes()<=available.min(self.cache_limit/2))
                        .map(RetainedInput::Split);
                    performance.record_log(&log.work);
                    spektrafilm_gpu::ExportInput::from(v)
                },
                _=>{ self.failed.store(true,Ordering::Release); return Err(DetailError::GpuExecutionFailed); }
            }
        } else {
            // Keep the first center off the shared fill worker queue.
            let data=if self.original_grid && phase==TilePhase::Fill {
                let prior=match window.take() {
                    Some(RetainedInput::Source(v))=>Some(v),
                    _=>None,
                };
                fill_checked_window(&self.source,self.mapped_slice(),self.width,self.height,outer,prior,cancel,true)?
            } else {fill_checked_window(&self.source,self.mapped_slice(),self.width,self.height,outer,None,cancel,false)?};
            read_ms=chain_started.elapsed().as_secs_f64()*1000.;
            data
        };
        *performance.source_read_ms.get_or_insert(0.)+=read_ms;
        let mut values=Vec::with_capacity(core.w*core.h*3);
        let mut resident=None;
        let mut can_expand=false;
        let mut suffix_scratch=scratch.take();
        let attempt=std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            if self.original_grid {
                // Same preview schedule and finite checks as a whole frame. Both
                // slices are compact: outer source and core+gutter destination.
                values.resize(core.w*core.h*3,0.);
                let proof = phase == TilePhase::Proof;
                let patch = !proof && outer.w*outer.h > crate::gpu_export::ZOOM_DISPATCH_PIXELS as usize;
                let mut tile = PreviewOutput::for_checked_region(
                    &input, full, rect(outer), rect(core), &mut values, proof, patch)?;
                if self.device_finish {tile.use_device_finish();} else {tile.finish_at_display();}
                if let Some(field)=self.fields.print_field() {tile.set_print_field(field);}
                if self.split.is_some() {
                    // No prefix and suffix buffer pools alive together.
                    let scope=self.backend.original_tile_scope(1,self.expanded_pixel_limit,suffix_scratch.take());
                    session.preview_from_log_into(&mut tile,self.backend,self.fields.enlarger.is_some().then_some(&*self.fields),
                        ||check_completion(cancel).is_ok())?;
                    suffix_scratch=self.backend.finish_original_tiles(scope,self.expanded_pixel_limit);
                } else {
                    if let Some(field)=self.fields.camera_field() {tile.set_camera_field(field);}
                    session.preview_into(&mut tile,self.backend,Some(&self.fields),
                        ||check_completion(cancel).is_ok())?;
                    can_expand=tile.supports_original_patch();
                }
            } else {
                let tile=TileContext{full_width:self.width as u32,full_height:self.height as u32,
                    x:outer.x as u32,y:outer.y as u32};
                let image=pipe.process_gpu_resident_tile_f32_controlled(&input,outer.w as u32,outer.h as u32,tile,
                    self.backend,Some(&self.fields),||check_completion(cancel).is_ok())?;
                if image.width as usize!=outer.w || image.height as usize!=outer.h ||
                    image.data.len()!=outer.w*outer.h*3 || !image.data.iter().all(|x|x.is_finite()) {
                    return None;
                }
                resident=Some(image);
            }
            Some(())
        }));
        // Unconfirmed work is fatal, including after a panic. It never authorizes
        // fallback, cache publication or another scientific allocation.
        check_completion(cancel)?;
        let submits=self.backend.thread_submits().saturating_sub(before);
        if !matches!(attempt,Ok(Some(()))) || submits==0 {
            self.failed.store(true,Ordering::Release);
            return Err(DetailError::GpuExecutionFailed);
        }
        *scratch=suffix_scratch;
        *performance.chain_ms.get_or_insert(0.)+=(chain_started.elapsed().as_secs_f64()*1000.-read_ms).max(0.);
        self.completed_submits.fetch_add(submits,Ordering::AcqRel);
        let copy_started=Instant::now();
        let display=|rgb:[f64;3]| {
            let linear=spektrafilm_core::output_color::to_linear_srgb(rgb,&pipe.params.io.output_color_space);
            let pixel=linear.map(|v|(v*self.brightness) as f32);
            if !pixel.iter().all(|v|v.is_finite()) {
                self.failed.store(true,Ordering::Release);
                return Err(DetailError::GpuExecutionFailed);
            }
            Ok(pixel)
        };
        if let Some(image)=resident {
            for y in core.y..core.y+core.h {
                check_completion(cancel)?;
                let offset=((y-outer.y)*outer.w+core.x-outer.x)*3;
                for pixel in image.data[offset..offset+core.w*3].chunks_exact(3) {
                    values.extend_from_slice(&display([pixel[0] as f64,pixel[1] as f64,pixel[2] as f64])?);
                }
            }
        }
        // Original tiles stay in the native linear output space. Transform
        // the requested sample once, after joining hits and fresh cores.
        check_completion(cancel)?;
        *performance.result_copy_ms.get_or_insert(0.)+=copy_started.elapsed().as_secs_f64()*1000.;
        // Keep at most one successfully validated expanded input, never more
        // than half the stage cache. Small budgets preserve output tiles only.
        if self.original_grid && self.split.is_none() && self.halo>0 && input.capacity()*4<=self.cache_limit/2 {
            *window=Some(RetainedInput::Source(SourceWindow{rect:outer,values:input.into_pixels()}));
        }
        Ok((values,can_expand))
    }
    fn patch_fits(&self,outer:Rect)->bool {
        outer.w*outer.h<=self.expanded_pixel_limit
    }
    /// The native execution, binding and preemption limits all apply to the
    /// expanded area. Never use edge clipping to admit a larger logical patch.
    fn single_patch(&self,r:Rect)->bool {
        self.original_grid && r.w<=512 && r.h<=512
            && self.patch_fits(Rect{x:0,y:0,w:(r.w+2*(self.halo+1)).min(self.width),
                h:(r.h+2*(self.halo+1)).min(self.height)})
    }
    pub(super) fn render_into(&self,pipe:&FrozenPipeline,request:Rect,sample:Rect,output:&mut[f32],cancel:&CancellationToken)->Result<DetailPerformance,DetailError> {
        check_completion(cancel)?;
        if !sample.valid(self.width,self.height) || output.len()!=sample.w*sample.h*3 {
            return Err(DetailError::InvalidGeometry("GPU detail output shape".into()));
        }
        if self.failed.load(Ordering::Acquire) {return Err(DetailError::GpuExecutionFailed);}
        let before=self.backend.thread_submits();
        let mut performance=DetailPerformance{tile_cache_hits:Some(0),tile_cache_misses:Some(0),
            source_read_ms:Some(0.),chain_ms:Some(0.),result_copy_ms:Some(0.),..Default::default()};
        let mut cache=self.cache.try_lock().map_err(|_|DetailError::Processing("GPU detail already rendering".into()))?;
        // Each original cell has an independent one-pixel display gutter.
        // Only its logical core participates in grid selection. For legacy
        // contexts adjacent cells still supply the external sampling pixels.
        let demand=if self.original_grid {request} else {sample};
        let first=(demand.x/self.core_width,demand.y/self.core_height);
        let last=((demand.x+demand.w-1)/self.core_width,(demand.y+demand.h-1)/self.core_height);
        let columns=last.0-first.0+1;
        let total=columns*(last.1-first.1+1);
        // A very broad filter can leave almost no usable core. A later pan or
        // zoom-out must obey the same limit that guarded the initial prepass.
        if self.original_grid && total>MAX_ORIGINAL_CELLS {
            return Err(DetailError::Unsupported("Original detail cell limit".into()));
        }
        // A shifted Android patch can straddle several canonical cells. Keep
        // the old route if they are already resident, or if this request needs
        // subdivision. The 128-cell check above always precedes this fast path.
        let canonical=|i:usize| self.core(first.0+i%columns,first.1+i/columns);
        // Tight edge cells use the same global coordinates, physical halo
        // and display gutter. A resident canonical/proof tile still wins.
        let compact=(total>1 || demand!=canonical(0)) && self.single_patch(demand)
            && !(0..total).all(|i|cache.tiles.contains_key(&canonical(i)));
        let total=if compact {1} else {total};
        let group=if self.original_grid {total} else {1};
        let mut missing=Vec::with_capacity(group);
        let pixels=self.expanded_pixel_limit;
        let mut scope=None;
        let session=pipe.export_session();
        if let Some(stamp)=self.source_stamp {stamp.check(&self.source)?;}
        let batches=self.original_grid.then(||BatchSample::begin(self.backend));
        for start in (0..total).step_by(group) {
            missing.clear();
            // Consume all current hits before inserting any misses. Otherwise
            // early misses could evict the proof or an overlapping pan before use.
            for i in start..(start+group).min(total) {
                check_completion(cancel)?;
                let cell=if compact {demand} else {canonical(i)};
                // In particular a clipped, one-cell output can reuse the
                // entire proof, or a shifted patch from an earlier viewport.
                let key=if self.original_grid && total==1 && !cache.tiles.contains_key(&cell) {
                    cache.tiles.keys().copied().find(|r|r.x<=demand.x && r.y<=demand.y
                        && r.x+r.w>=demand.x+demand.w && r.y+r.h>=demand.y+demand.h).unwrap_or(cell)
                } else {cell};
                cache.clock=cache.clock.wrapping_add(1);
                let touched=cache.clock;
                if let Some(tile)=cache.tiles.get_mut(&key) {
                    *performance.tile_cache_hits.as_mut().unwrap()+=1;
                    let started=Instant::now();
                    tile.touched=touched;
                    copy_core(&tile.values,self.payload(key),key,demand,sample,output,cancel)?;
                    *performance.result_copy_ms.as_mut().unwrap()+=started.elapsed().as_secs_f64()*1000.;
                } else if self.original_grid && total==1 && let Some(pair)=cache.adjacent_cores(demand) {
                    let started=Instant::now();
                    for k in pair {
                        let tile=cache.tiles.get_mut(&k).unwrap();
                        tile.touched=touched;
                        copy_core(&tile.values,self.payload(k),k,demand,sample,output,cancel)?;
                        *performance.tile_cache_hits.as_mut().unwrap()+=1;
                    }
                    *performance.result_copy_ms.as_mut().unwrap()+=started.elapsed().as_secs_f64()*1000.;
                } else {missing.push(key);}
            }
            if missing.is_empty() {continue;}
            if self.original_grid {
                if scope.is_none() && self.split.is_none() {
                    // Exactly one group of original cells. A hit issues no GPU work.
                    // All exits before the last successful check drop the live pool.
                    scope=Some(self.backend.original_tile_scope(missing.len(),pixels,cache.scratch.take()));
                }
                missing.sort_unstable_by_key(|&cell| {
                    let dx=(2*cell.x+cell.w).abs_diff(2*demand.x+demand.w) as u64;
                    let dy=(2*cell.y+cell.h).abs_diff(2*demand.y+demand.h) as u64;
                    (dx*dx+dy*dy,cell.y,cell.x)
                });
            }
            if self.original_grid && self.split.is_some() && missing.len()>1 {
                let mut idx=0;
                while idx<missing.len() {
                    check_completion(cancel)?;
                    let chunk_budget=self.cache_limit.saturating_sub(cache.bytes).min(16*1024*1024);
                    let mut chunk_cells=Vec::new();
                    let mut chunk_bytes=0usize;
                    while idx<missing.len() {
                        let cell=missing[idx];
                        let payload=self.payload(cell);
                        let outer=payload.expand(self.halo,self.width,self.height);
                        let need=outer.w.saturating_mul(outer.h).saturating_mul(12);
                        if !chunk_cells.is_empty() && chunk_bytes.saturating_add(need)>chunk_budget {
                            break;
                        }
                        chunk_cells.push((cell,payload,outer));
                        chunk_bytes=chunk_bytes.saturating_add(need);
                        idx+=1;
                    }
                    let mut prepared:Vec<(Rect,Rect,Rect,Vec<f32>)>=Vec::with_capacity(chunk_cells.len());
                    let mut chunk_window=cache.input.take();
                    let mut queued=0usize;
                    for (cell,payload,outer) in chunk_cells {
                        check_completion(cancel)?;
                        let need=outer.w.saturating_mul(outer.h).saturating_mul(12);
                        let avail=cache.spare(self.cache_limit,queued,need);
                        let input=self.render_split_prefix(pipe,outer,TilePhase::Fill,cancel,&mut performance,&mut chunk_window,avail,&mut cache.scratch)?;
                        queued=queued.saturating_add(input.capacity()*4);
                        chunk_window=chunk_window.filter(|v|v.bytes()<=cache.spare(self.cache_limit,queued,0));
                        prepared.push((cell,payload,outer,input));
                    }
                    let suffix_scope=self.backend.original_tile_scope(prepared.len(),pixels,cache.scratch.take());
                    for (cell,payload,outer,input) in prepared {
                        check_completion(cancel)?;
                        *performance.tile_cache_misses.as_mut().unwrap()+=1;
                        let charged=input.capacity()*4;
                        let input=spektrafilm_gpu::ExportInput::from(input);
                        let values=self.render_split_suffix(&session,payload,outer,TilePhase::Fill,&input,cancel,&mut performance)?;
                        drop(input);
                        let started=Instant::now();
                        copy_core(&values,payload,cell,demand,sample,output,cancel)?;
                        *performance.result_copy_ms.as_mut().unwrap()+=started.elapsed().as_secs_f64()*1000.;
                        check_completion(cancel)?;
                        queued-=charged;
                        chunk_window=chunk_window.filter(|v|v.bytes()<=cache.spare(self.cache_limit,queued,values.capacity()*4));
                        self.insert(&mut cache,cell,values);
                    }
                    debug_assert_eq!(queued,0);
                    check_completion(cancel)?;
                    cache.input=chunk_window;
                    cache.scratch=self.backend.finish_original_tiles(suffix_scope,pixels);
                }
            } else {
                for &cell in &missing {
                    check_completion(cancel)?;
                    let payload=self.payload(cell);
                    *performance.tile_cache_misses.as_mut().unwrap()+=1;
                    let mut window=cache.input.take();
                    let available=self.cache_limit.saturating_sub(cache.bytes);
                    let (values,_)=self.render_one(pipe,&session,payload,TilePhase::Fill,cancel,&mut performance,&mut window,&mut cache.scratch,available)?;
                    let started=Instant::now();
                    copy_core(&values,payload,cell,demand,sample,output,cancel)?;
                    *performance.result_copy_ms.as_mut().unwrap()+=started.elapsed().as_secs_f64()*1000.;
                    check_completion(cancel)?;
                    // Commit the pair only after the output copy and its last
                    // cancellation check. Multi-cell callers keep the entire output LRU.
                    if total==1 {
                        cache.input=window.filter(|w|self.split.is_none() ||
                            w.bytes()+values.capacity()*4<=available);
                    }
                    self.insert(&mut cache,cell,values);
                }
            }
        }
        check_completion(cancel)?;
        if let Some(s)=scope {
            cache.scratch=self.backend.finish_original_tiles(s,pixels);
        }
        performance.gpu_submit_delta=Some(self.backend.thread_submits().saturating_sub(before));
        if let Some(batches)=batches {performance.batches=Some(batches.finish(self.backend));}
        let cpu_gamut = !self.device_finish && pipe.can_defer_gpu_gamut();
        if self.original_grid && (cpu_gamut || self.brightness!=1. || pipe.params.io.output_color_space!="sRGB") {
            let started=Instant::now();
            let bands = spektrafilm_gpu::PreviewBands::for_pixels(sample.w*sample.h);
            let space = &pipe.params.io.output_color_space;
            let brightness = self.brightness;
            let invalid = std::sync::atomic::AtomicBool::new(false);
            let stride = sample.w * 3;
            for block in output.chunks_mut(128 * stride) {
                check_completion(cancel)?;
                let rows = (block.len() / stride).div_ceil(bands.stripes());
                let items = block.chunks_mut(rows * stride).collect();
                bands.run_many(items, |pixels| {
                    for row in pixels.chunks_exact_mut(stride) {
                        if check_completion(cancel).is_err() { return; }
                        for pixel in row.chunks_exact_mut(3) {
                            let rgb=[pixel[0] as f64,pixel[1] as f64,pixel[2] as f64];
                            // Preserve the pre-gamut cache across brightness edits.
                            // Whole-frame exports multiply brightness before f32 conversion.
                            let rgb = if cpu_gamut { pipe.finish_export_pixel(rgb) } else { rgb };
                            let linear=spektrafilm_core::output_color::to_linear_srgb(rgb,space);
                            let display=linear.map(|v|(v*brightness) as f32);
                            if !display.iter().all(|v|v.is_finite()) {
                                invalid.store(true,Ordering::Release);
                                return;
                            }
                            pixel.copy_from_slice(&display);
                        }
                    }
                });
                check_completion(cancel)?;
                if invalid.load(Ordering::Acquire) {
                    self.failed.store(true,Ordering::Release);
                    return Err(DetailError::GpuExecutionFailed);
                }
            }
            *performance.result_copy_ms.get_or_insert(0.)+=started.elapsed().as_secs_f64()*1000.;
        }
        if let Some(stamp)=self.source_stamp {stamp.check(&self.source)?;}
        check_completion(cancel)?;
        Ok(performance)
    }
    pub(super) fn clear_cache(&self)->Result<(),DetailError> {
        let mut c=self.cache.lock().map_err(|_|DetailError::Processing("GPU cache lock".into()))?;
        if let Some(state)=&self.split {
            state.lock().map_err(|_|DetailError::Processing("FilmLog cache lock".into()))?.clear();
        }
        c.tiles.clear();c.input=None;c.scratch=None;c.bytes=0;Ok(())
    }
    pub(super) fn cache_bytes(&self)->Result<usize,DetailError> {
        let cache=self.cache.lock().map_err(|_|DetailError::Processing("GPU cache lock".into()))?;
        Ok(cache.bytes+cache.input_bytes())
    }
}
/// The first and last cells supply the outer gutter. Interior overlaps never
/// overwrite a neighbour's logical pixels, independent of cache or draw order.
fn copy_core(values:&[f32],payload:Rect,cell:Rect,demand:Rect,sample:Rect,output:&mut[f32],
             cancel:&CancellationToken)->Result<(),DetailError> {
    let left=if cell.x<=demand.x {sample.x} else {cell.x};
    let right=if cell.x+cell.w>=demand.x+demand.w {sample.x+sample.w} else {cell.x+cell.w};
    let top=if cell.y<=demand.y {sample.y} else {cell.y};
    let bottom=if cell.y+cell.h>=demand.y+demand.h {sample.y+sample.h} else {cell.y+cell.h};
    debug_assert!(left>=payload.x && right<=payload.x+payload.w);
    debug_assert!(top>=payload.y && bottom<=payload.y+payload.h);
    for y in top..bottom {check_completion(cancel)?;
        let src=((y-payload.y)*payload.w+left-payload.x)*3;
        let dst=((y-sample.y)*sample.w+left-sample.x)*3;
        output[dst..dst+(right-left)*3].copy_from_slice(&values[src..src+(right-left)*3]);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{detail::DetailContext, mobile::{MobileParams, PreviewMetering, PREVIEW_METERING_ALGORITHM}};
    use std::{fs, path::{Path, PathBuf}, sync::atomic::AtomicU64};
    struct Root(PathBuf);
    impl Drop for Root {fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
    #[cfg(any(target_os="android",target_os="linux"))]
    #[test]
    fn read_ahead_never_crosses_the_image_or_hints_sparse_rows() {
        let r=Rect{x:0,y:64,w:8192,h:64};
        assert_eq!(camera_read_ahead(8192,6144,r),Some((128*8192*12,512*1024)));
        assert_eq!(camera_read_ahead(8192,129,r),Some((128*8192*12,8192*12)));
        assert_eq!(camera_read_ahead(8192,128,r),None);
        assert_eq!(camera_read_ahead(8192,6144,Rect{w:8191,..r}),None);
        assert_eq!(camera_read_ahead(8192,6144,Rect{x:16,w:256,..r}),None);
    }
    fn config(w:u32,h:u32)->DetailConfig {
        let mut params=MobileParams::default();
        params.paper_stock="kodak_2383".into();params.auto_exposure=true;
        params.film_exposure_ev=0.75;params.brightness_ev=0.25;params.seed=9127;
        params.preview_metering=Some(PreviewMetering {
            algorithm:PREVIEW_METERING_ALGORITHM.into(),source_revision:"gpu-fixture".into(),
            mapping_revision:"oriented-original-v1:snapshot=gpu-fixture:meter-grid:linear-bilinear-center-v1".into(),
            data_revision:"bundled-v1".into(),owner:"owner-v1".into(),method:params.metering.clone(),width:256,height:181,ev:1.25,
        });
        DetailConfig{original_grid:false,original_patch_only:false,gpu_attempt:true,region_output:true,initial_region:None,width:w,height:h,params,
            source_revision:"gpu-fixture".into(),mapping_revision:"oriented-original-v1:snapshot=gpu-fixture:bilinear-center-v1:working".into(),
            data_revision:"bundled-v1".into(),memory_budget_bytes:512*MIB,disk_budget_bytes:1024*1024*1024,
            stage_cache_bytes:CELL*CELL*24,spectrum_cache_bytes:128*1024}
    }
    fn root()->Root {static N:AtomicU64=AtomicU64::new(0);
        let p=std::env::temp_dir().join(format!("detail-real-gpu-{}-{}",std::process::id(),N.fetch_add(1,Ordering::Relaxed)));
        fs::create_dir(&p).unwrap();Root(p)}
    fn source(root:&Path,w:u32,h:u32)->(PathBuf,Vec<f32>) {
        let mut data=Vec::new();
        for y in 0..h {for x in 0..w {
            // Different left/right luminance makes accidental ROI AE conspicuous.
            let base=if x<w/2 {0.015} else {0.8};
            data.extend([base+(x%17) as f32*0.001,base*0.7+(y%11) as f32*0.002,
                if x==w/2 && y==h/2 {8.} else {base*1.3}]);
        }}
        let path=root.join("source.f32le");fs::write(&path,data.iter().flat_map(|x|x.to_le_bytes()).collect::<Vec<_>>()).unwrap();(path,data)
    }
    fn data_dir()->PathBuf {PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../data")}

    pub(super) fn original_config(w: u32, h: u32) -> DetailConfig {
        let mut c = config(w, h);
        c.original_grid = true;
        c.memory_budget_bytes = 672 * MIB;
        c.stage_cache_bytes = 32 * MIB;
        c.spectrum_cache_bytes = 0;
        c.params.diffusion_filter = "black_pro_mist".into();
        c.initial_region = Some(Rect {x: 497, y: 0, w: 64, h: 53});
        c
    }


    #[test]
    #[ignore="serialized 50 MP Vulkan cold session and complete visible coverage"]
    fn real_gpu_wide_cold_50mp_original_proof_and_full_coverage() {
        use std::io::{Seek,SeekFrom,Write};
        let (w,h)=(6144u32,8192u32);
        let dir=root();
        let path=dir.0.join("portrait.f32le");
        let mut file=File::create(&path).unwrap();
        file.set_len(u64::from(w)*u64::from(h)*12).unwrap();
        for y in 0..h {
            let x=if (3000..5200).contains(&y) {2176} else {w-1};
            let mut row=Vec::new();
            for i in 0..if x==2176 {1792} else {1} {
                for v in [0.12+((i+y*3)%217) as f32/242.,(y%113) as f32/130.,
                          if y==h-1 {14.} else {0.2+(i%95) as f32/128.}] {
                    row.extend_from_slice(&v.to_le_bytes());
                }
            }
            file.seek(SeekFrom::Start(u64::from(y*w+x)*12)).unwrap();
            file.write_all(&row).unwrap();
        }
        drop(file);
        let view=Rect{x:2372,y:3196,w:1400,h:1800};
        // Keep comparison and transfer encoding outside both clocks. Allow
        // independent host processes to counterbalance pipeline warm-up.
        let order=if std::env::var("FILMROOM_TEST_CANDIDATE_FIRST").as_deref()==Ok("1")
            {[127,63]} else {[63,127]};
        let mut reference=BTreeMap::new();
        let mut prior_proof=None;
        for (stock,route,mm) in [
            ("kodak_portra_400","print",35.),
            ("cinestill_800t","print",35.),
            ("cinestill_800t","print",18.08),
            ("kodak_trix","direct",8.),
            ("kodak_portra_400","direct",120.),
        ] {
          for (arm,mask) in order.into_iter().enumerate() {
          crate::preview_experiment::with_mask(mask,|| {
            let token=CancellationToken::new();
            let mut c=original_config(w,h);
            c.original_patch_only=true;
            c.memory_budget_bytes=551*MIB;
            c.params=MobileParams::default();
            c.params.diffusion_filter="black_pro_mist".into();
            c.params.diffusion_strength=0.5;
            c.params.film_stock=stock.into();
            c.params.paper_stock=if stock=="kodak_trix" {"kodak_2302"} else {"kodak_2383"}.into();
            c.params.output_route=route.into();
            c.params.film_format_mm=mm;
            c.initial_region=Some(view);
            let mut rendered=BTreeMap::new();
            let start=Instant::now();
            let ctx=DetailContext::build(c,&data_dir(),&path,&dir.0,&token).unwrap();
            let gpu=ctx.gpu.as_ref().unwrap();
            let grid=ctx.original_grid().unwrap();
            let before=gpu.backend.thread_submits();
            let proof=ctx.render_region(grid.proof_rect,&token).unwrap();
            assert_eq!(before,gpu.backend.thread_submits());
            assert!(spektrafilm_gpu::finite_f32(&proof.rgb));
            let center=start.elapsed();
            // The first display tile is already published. Keep those exact
            // pixels even if later tiles evict the native proof from the LRU.
            assert_eq!(proof.sample_rect,gpu.payload(grid.proof_rect));
            assert!(rendered.insert(grid.proof_rect,proof.rgb).is_none());
            let collect=|m:&DetailPerformance|[
                m.film_log_blocks,m.film_log_pixels,m.film_log_hit_pixels,
                m.scatter_pixels,m.box_pixels,m.reused_rows,m.gpu_submit_delta
            ].map(|n|n.unwrap_or(0));
            let mut work=collect(&gpu.performance);
            let proof_work=work;
            if mm==18.08 {
                assert!(gpu.split.is_some() && work[0]>0 && work[3]>0 && work[4]>0);
                if arm==0 {prior_proof=Some((work[0],work[1]));}
                else {
                    let (blocks,pixels)=prior_proof.unwrap();
                    if mask==127 {assert!(work[0]<=blocks && work[1]<=pixels);}
                    else {assert!(blocks<=work[0] && pixels<=work[1]);}
                }
            }
            let mut covered=0;
            let mut cells=0;
            let (mut peak,mut sum,mut samples,mut levels)=(0f32,0f64,0usize,0u8);
            let srgb=|v:f32| {
                let x=f64::from(v.clamp(0.,1.));
                ((if x<=0.0031308 {12.92*x} else {1.055*x.powf(1./2.4)-0.055})*255.+0.5) as u8
            };
            for y in view.y/gpu.core_height..=(view.y+view.h-1)/gpu.core_height {
                for x in view.x/gpu.core_width..=(view.x+view.w-1)/gpu.core_width {
                    let core=gpu.core(x,y);
                    if core!=grid.proof_rect {
                        let r=gpu.payload(core);
                        let mut tile=vec![f32::NAN;r.w*r.h*3];
                        let report=ctx.render_region_into_measured(core,&mut tile,&token).unwrap().unwrap();
                        for (n,amount) in work.iter_mut().zip(collect(&report)) {*n+=amount;}
                        assert!(spektrafilm_gpu::finite_f32(&tile));
                        assert!(rendered.insert(core,tile).is_none());
                    }
                    covered+=((core.x+core.w).min(view.x+view.w)-core.x.max(view.x))
                        *((core.y+core.h).min(view.y+view.h)-core.y.max(view.y));
                    cells+=1;
                }
            }
            assert_eq!(covered,view.w*view.h);
            assert_eq!(rendered.len(),cells);
            assert!(cells<=128 && gpu.backend.is_healthy());
            eprintln!("COLD_NATIVE_50MP {stock} {mm}mm {route} mask={mask} split={} cells={cells} center={center:?} complete={:?} field={:?} proof={:?} [blocks,log_px,hit_px,scatter_px,box_px,rows,submits] proof_work={proof_work:?} complete_work={work:?}",
                gpu.split.is_some(),start.elapsed(),gpu.performance.global_fields_ms,gpu.performance.proof_tile_ms);
            if arm==0 {
                assert!(reference.is_empty());
                reference=rendered;
            } else {
                for (core,tile) in rendered {
                    let old=reference.remove(&core).unwrap();
                    assert_eq!(old.len(),tile.len());
                    for (a,b) in old.into_iter().zip(tile) {
                        let delta=(a-b).abs();
                        peak=peak.max(delta);
                        sum+=f64::from(delta);
                        samples+=1;
                        levels=levels.max(srgb(a).abs_diff(srgb(b)));
                    }
                }
                assert!(reference.is_empty() && samples>=covered*3);
                let mean=sum/samples as f64;
                eprintln!("A/B original {stock} {mm} samples={samples} peak={peak} mean={mean} srgb={levels}");
                assert!(peak<0.002 && mean<0.00002 && levels<=1);
            }
          });
          }
        }
    }

    #[test]
    #[ignore="serialized Vulkan: compare original proof to exported file at residency boundaries"]
    fn original_threshold_compare_actual_file() {
        // 8mm fits even during construction. 35mm only fits after the
        // prepass. At 60mm even the retained working set requires tiles.
        for (mm, tiled) in [(8.,false), (35.,true), (60.,true)] {
            check_original_export_boundary(mm, tiled);
        }
    }

    fn check_original_export_boundary(mm: f64, tiled: bool) {
        let token = CancellationToken::new();
        let (w,h) = (1539u32, 1025u32);
        let dir = root();
        let (path,_input) = source(&dir.0,w,h);
        let mut c = original_config(w,h);
        c.original_patch_only = true;
        c.memory_budget_bytes = 551*MIB;
        let stock = "kodak_portra_400";
        c.params.film_stock = stock.into();
        c.params.output_route = "print".into();
        c.params.film_format_mm = mm;
        c.params.diffusion_filter = "black_pro_mist".into();
        c.params.diffusion_strength = 0.5;
        c.params.paper_stock = "kodak_2383".into();
        let ctx = DetailContext::build(c.clone(),&data_dir(),&path,&dir.0,&token).unwrap();
        let gpu = ctx.gpu.as_ref().unwrap();
        let budget = 512;
        assert_eq!(gpu.device_finish, tiled);
        let output = dir.0.join("file.f32le");
        let load = |id: &str| spektrafilm_core::profile::load_profile_by_name(&data_dir(), id).unwrap();
        let mut progress = crate::streamed_progress::Reporter::new(|_| {});
        let metrics = crate::gpu_export::export(
            None, &ctx.pipe.params, stock, &c.params.paper_stock,
            &load(stock), &load(&c.params.paper_stock), &data_dir(),
            &path, &output, None, false, w, h, budget, c.params.brightness_ev,
            &mut || false, &mut progress, &mut None,
        ).unwrap();
        assert!(metrics.gpu.active);
        assert_eq!(metrics.metered_ev, ctx.metered_ev());
        assert_eq!(metrics.gpu.export_counters.unwrap()[0] > 0, tiled);
        let file = fs::read(output).unwrap();
        assert_eq!(file.len(),w as usize*h as usize*12);
        let proof = ctx.original_grid().unwrap().proof_rect;
        let region = ctx.render_region(proof,&token).unwrap();
        let a = region.sample_rect;
        for (dy,row) in region.rgb.chunks_exact(a.w*3).enumerate() {
            let off = ((a.y + dy) * w as usize + a.x) * 12;
            for (value, expect) in row.iter().zip(file[off..off+a.w*12].chunks_exact(4)) {
                assert_eq!(value.to_le_bytes().as_slice(), expect, "{mm}mm y={}", a.y+dy);
            }
        }
    }

    #[test]
    #[ignore="serialized Vulkan: real original source, proof, shifted ROI, export and cache eviction"]
    fn real_gpu_wide_original_matches_export_and_keeps_global_phase() {
        let token=CancellationToken::new();
        for (stock,route,w,h,mm,print) in [
            ("cinestill_800t","print",2053u32,83u32,8.,"off"),
            ("cinestill_800t","print",4099,297,8.,"off"),
            ("cinestill_800t","print",4099,297,18.08,"off"),
            ("cinestill_800t","print",4099,297,18.64,"off"),
            ("kodak_trix","direct",8192,147,8.,"off"),
            ("kodak_portra_400","direct",6147,189,9.,"off"),
            ("cinestill_800t","print",8192,147,8.,"off"),
            ("cinestill_800t","print",4099,297,18.08,"pro_mist"),
            ("kodak_portra_400","print",2053,83,35.,"black_pro_mist"),
            ("kodak_portra_400","print",2049,117,120.,"cinebloom"),
            ("kodak_portra_400","print",2149,1555,120.,"glimmerglass"),
            ("kodak_portra_400","print",6147,189,9.,"glimmerglass"),
        ] {
            let dir=root();
            let (path,input)=source(&dir.0,w,h);
            let mut c=original_config(w,h);
            c.original_patch_only=true;
            c.memory_budget_bytes=551*MIB;
            c.params.film_stock=stock.into();
            c.params.output_route=route.into();
            c.params.film_format_mm=mm;
            c.params.print_diffusion_filter=print.into();
            c.params.print_diffusion_strength=0.5;
            if mm==120. {c.params.diffusion_filter=if h==117 {"off"} else {"glimmerglass"}.into();}
            c.params.diffusion_strength=0.5;
            c.params.paper_stock=if stock=="kodak_trix" {"kodak_2302"} else {"kodak_2383"}.into();
            c.initial_region=Some(Rect{x:w as usize/2-47,y:1,w:128,h:h as usize-3});
            let ctx=DetailContext::build(c.clone(),&data_dir(),&path,&dir.0,&token).unwrap();
            let gpu=ctx.gpu.as_ref().unwrap();
            assert_eq!(gpu.fields.enlarger.is_some(),print!="off");
            assert_eq!(gpu.split.is_some(),w*h>1024*1024 && mm!=120.,"{stock} {w}×{h}");
            if stock=="cinestill_800t" {
                let mut params=ctx.pipe.params.clone();
                params.film_render.halation.boost_ev=0.;
                params.film_render.halation.headroom_ev=0.;
                let old=ctx.pipe.clone().with_params(params);
                let tap=old.tap_gpu_resident_tile_f32_controlled(&input,w,h,
                    TileContext{full_width:w,full_height:h,x:0,y:0},gpu.backend,None,
                    spektrafilm_gpu::ChainStop::Front,||true).unwrap();
                let maximum=tap.data.iter().map(|v|*v as f32).fold(0f32,f32::max);
                assert_eq!(gpu.fields.highlight_max_raw,Some(maximum));
            }
            // A shared field can hide a reduction or scatter error on both
            // sides. Construct an independent full-frame export reference.
            let read=|x:u32,y:u32,width:u32,height:u32| {
                let mut values=Vec::with_capacity((width*height*3)as usize);
                for row in y..y+height {
                    let offset=((row*w+x)*3) as usize;
                    values.extend_from_slice(&input[offset..offset+width as usize*3]);
                }
                Some(values)
            };
            let independent=ctx.pipe.diffusion_scattered_fields_gpu_tiled_controlled(
                w,h,w,h,read,||true,gpu.backend).unwrap();
            assert_eq!(independent.highlight_max_raw,gpu.fields.highlight_max_raw);
            // An actual whole-frame export builds its fields inline. Supplying
            // a separate host prepass here would change the rounding oracle.
            let resident = ctx.pipe.gpu_diffusion_working_bytes(w,h).is_some_and(|peak|
                crate::gpu_export::tile_plan(w,h,0,512,gpu.backend.max_storage_buffer_binding_size(),peak)
                    .is_ok_and(|p| p.whole));
            let full = if resident {
                ctx.pipe.process_gpu_resident_cpu_gamut_f32_controlled(&input,w,h,gpu.backend,||true)
            } else {
                ctx.pipe.process_gpu_resident_tile_f32_controlled(&input,w,h,
                    TileContext{full_width:w,full_height:h,x:0,y:0},gpu.backend,Some(&independent),||true)
            }.unwrap();
            // The resident oracle above has an f64 CPU display transform.
            // Compare device-finished patches to the actual tiled RGB32F
            // export as well, using the same fixed metering and exposure.
            let file_rgb = if gpu.device_finish {
                let output = dir.0.join("tiled.f32le");
                let load = |id: &str| spektrafilm_core::profile::load_profile_by_name(&data_dir(), id).unwrap();
                let mut progress = crate::streamed_progress::Reporter::new(|_| {});
                let metrics = crate::gpu_export::export(
                    None, &ctx.pipe.params, stock, &c.params.paper_stock,
                    &load(stock), &load(&c.params.paper_stock), &data_dir(),
                    &path, &output, None, false, w, h, 512, c.params.brightness_ev,
                    &mut || false, &mut progress, &mut None,
                ).unwrap();
                assert!(metrics.gpu.active);
                assert_eq!(metrics.metered_ev, ctx.metered_ev());
                let file = fs::read(output).unwrap();
                assert_eq!(file.len(), w as usize * h as usize * 12);
                Some(file)
            } else { None };
            let mut levels=0u8;
            let mut max=0f32;
            let mut sum=0f64;
            let mut count=0;
            let grid=ctx.original_grid().unwrap();
            let proof=grid.proof_rect;
            let submissions=gpu.backend.thread_submits();
            let _=ctx.render_region(proof,&token).unwrap();
            assert_eq!(submissions,gpu.backend.thread_submits());
            let areas=[proof,c.initial_region.unwrap(),Rect{x:496,y:0,w:89,h:h as usize},
                       Rect{x:w as usize-83,y:3,w:83,h:h as usize-3}];
            for r in areas.into_iter().flat_map(|a| (0..a.h).step_by(512).map(move |dy|
                Rect{y:a.y+dy,h:(a.h-dy).min(512),..a})) {
                let region=ctx.render_region(r,&token).unwrap();
                let a=region.sample_rect;
                if let Some(file) = &file_rgb {
                    for (dy, row) in region.rgb.chunks_exact(a.w * 3).enumerate() {
                        let off = ((a.y + dy) * w as usize + a.x) * 12;
                        for (channel, (value, expect)) in row.iter()
                            .zip(file[off..off + a.w * 12].chunks_exact(4)).enumerate() {
                            assert_eq!(value.to_le_bytes().as_slice(), expect,
                                "tiled export {stock} {w}x{h} {a:?} row={dy} sample={channel}");
                        }
                    }
                }
                let mut reference_rgb=Vec::with_capacity(region.rgb.len());
                for y in 0..a.h {
                    for x in 0..a.w {
                        let i=((a.y+y)*w as usize+a.x+x)*3;
                        let v=&full.data[i..i+3];
                        let rgb=spektrafilm_core::output_color::to_linear_srgb(
                            [v[0] as f64,v[1] as f64,v[2] as f64],&ctx.pipe.params.io.output_color_space);
                        for channel in 0..3 {
                            let reference=(rgb[channel]*2f64.powf(c.params.brightness_ev)) as f32;
                            reference_rgb.push(reference);
                            let err=(reference-region.rgb[(y*a.w+x)*3+channel]).abs();
                            max=max.max(err);
                            sum+=err as f64;
                            count+=1;
                        }
                    }
                }
                let encoded=crate::mobile::linear_srgb_to_rgba8(&reference_rgb);
                let actual=crate::mobile::linear_srgb_to_rgba8(&region.rgb);
                assert_eq!(actual.len(),encoded.len());
                for (i,(&a,&b)) in actual.iter().zip(&encoded).enumerate() {
                    if i%4==3 {assert_eq!(a,b);} else {levels=levels.max(a.abs_diff(b));}
                }
            }
            let mean=sum/count as f64;
            eprintln!("INDEPENDENT_WIDE {stock} {mm}mm {w}x{h} print={print} samples={count} peak={max} mean={mean} srgb={levels}");
            assert!(count>0 && levels<=1);
            assert!(max<0.002 && mean<0.00002);
            // The full resident oracle uses CPU gamut. Actual tiled
            // on-device exports are compared separately against the file.
            if file_rgb.is_some() {
                eprintln!("TILED_RGB32F {stock} {w}x{h} samples={count} changed=0");
            } else {
                assert_eq!(max, 0., "resident export precision for {stock} {w}x{h}");
                assert_eq!(levels, 0);
            }
            ctx.clear_cache().unwrap();
            if let Some(state)=&gpu.split {assert!(state.lock().unwrap().empty());}
            let cut=CancellationToken::new();
            cut.cancel_after_checks(18);
            assert!(matches!(ctx.render_region(proof,&cut),Err(DetailError::Cancelled)));
            assert_eq!(ctx.cache_bytes().unwrap(),0);
            assert!(ctx.render_region(proof,&token).is_ok());
        }
    }

    #[cfg(unix)]
    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_reuse_matches_uncached_strength_kernel_brightness_and_pressure() {
        use sha2::{Sha256,Digest};
        use std::{os::unix::fs::symlink,sync::Arc};
        let root=root();
        let data=root.0.join("data");
        fs::create_dir(&data).unwrap();
        for file in fs::read_dir(data_dir()).unwrap().flatten() {
            if file.file_name()!=".prepared-v2" {
                symlink(file.path(),data.join(file.file_name())).unwrap();
            }
        }
        let lut="luts/spectral_upsampling/irradiance_xy_tc.npy";
        let contents=fs::read(data.join(lut)).unwrap();
        let manifest=format!("assets-v2:original-gpu\n{lut}\t{}\t{:x}\n",contents.len(),Sha256::digest(&contents));
        fs::write(data.join(".prepared-v2"),&manifest).unwrap();
        let (w,h)=(1601,259);
        let (path,_)=source(&root.0,w,h);
        let mut c=original_config(w,h);
        c.original_patch_only=true;
        c.data_revision=format!("{:x}",Sha256::digest(&manifest));
        c.memory_budget_bytes=478*MIB;
        c.params.diffusion_strength=0.54;
        let token=CancellationToken::new();
        let slot=Arc::new(ReuseSlot::new(&data,48*MIB).unwrap());
        let build=|c:&DetailConfig,cache:bool| DetailContext::build_with_slot(c.clone(),&data,
            &path,&root.0,&token,cache.then(||slot.clone())).unwrap();
        let edge=Rect{x:1232,y:0,w:369,h:259};
        let read=|ctx:&Arc<DetailContext>| {
            let payload=edge.expand(1,w as usize,h as usize);
            let mut pixels=vec![f32::NAN;payload.w*payload.h*3];
            let stats=ctx.render_region_into_measured(edge,&mut pixels,&token).unwrap().unwrap();
            assert!(pixels.iter().all(|v|v.is_finite()));
            let waits=stats.batches.as_ref().unwrap();
            assert_eq!(waits.stage_counts.iter().sum::<u64>(),stats.gpu_submit_delta.unwrap());
            (pixels,stats)
        };
        let expected=|c:&DetailConfig|read(&build(c,false)).0;
        let first=build(&c,true);
        let check_build=|ctx:&DetailContext|{
            let p=ctx.build_performance().unwrap();
            assert_eq!(p.batches.as_ref().unwrap().stage_counts.iter().sum::<u64>(),p.gpu_submit_delta.unwrap());
        };
        check_build(&first);
        assert_eq!(first.build_performance().unwrap().camera_field_hits,Some(0));
        let before=read(&first).0;
        drop(first);
        c.params.diffusion_strength=1.42;
        let changed=build(&c,true);
        check_build(&changed);
        let report=changed.build_performance().unwrap();
        assert_eq!(report.camera_field_hits,Some(1));
        assert_eq!(report.spectral_hits,Some(1));
        assert_eq!(report.linear_tiles_restored,Some(0));
        assert_eq!(changed.pregrain_metrics().spatial_bytes_read,0);
        assert!(changed.backend_info().gpu_batches>0);
        let pixels=read(&changed).0;
        assert_ne!(before,pixels);
        assert_eq!(pixels,expected(&c));
        drop(changed);
        c.params.brightness_ev=-0.45;
        let brighter=build(&c,true);
        assert_eq!(brighter.build_performance().unwrap().camera_field_hits,Some(1));
        assert!(brighter.build_performance().unwrap().linear_tiles_restored.unwrap()>0);
        let (pixels,stats)=read(&brighter);
        assert_eq!(stats.gpu_submit_delta,Some(0));
        assert_eq!(pixels,expected(&c));
        drop(brighter);
        c.params.print_exposure_ev=0.4;
        let print=build(&c,true);
        check_build(&print);
        assert_eq!(print.build_performance().unwrap().camera_field_hits,Some(1));
        assert_eq!(print.build_performance().unwrap().linear_tiles_restored,Some(0));
        assert_eq!(print.pregrain_metrics().spatial_bytes_read,0);
        let (reprinted,stats)=read(&print);
        assert_ne!(pixels,reprinted);
        assert!(stats.gpu_submit_delta.unwrap()>0);
        assert_eq!(reprinted,expected(&c));
        drop(print);
        c.params.diffusion_size=1.001;
        let resized=build(&c,true);
        assert_eq!(resized.build_performance().unwrap().camera_front_hits,Some(1));
        assert_eq!(resized.build_performance().unwrap().camera_field_hits,Some(0));
        assert_eq!(resized.pregrain_metrics().spatial_bytes_read,0);
        assert_eq!(read(&resized).0,expected(&c));
        drop(resized);
        // A physical stock needs the full-frame maximum even without
        // diffusion. Neither toggling mist nor a late brightness edit may
        // force another scan or substitute an unboosted optical field.
        let mut heavy=c.clone();
        heavy.params.film_stock="cinestill_800t".into();
        heavy.params.diffusion_filter="off".into();
        let clear=build(&heavy,true);
        assert!(clear.pregrain_metrics().spatial_bytes_read>0);
        assert_eq!(clear.build_performance().unwrap().maximum_hits,Some(0));
        let maximum=clear.gpu.as_ref().unwrap().fields.highlight_max_raw.unwrap();
        assert!(maximum.is_finite());
        drop(clear);
        heavy.params.diffusion_filter="black_pro_mist".into();
        let mist=build(&heavy,true);
        assert_eq!(mist.build_performance().unwrap().maximum_hits,Some(1));
        assert_eq!(mist.gpu.as_ref().unwrap().fields.highlight_max_raw,Some(maximum));
        assert_eq!(read(&mist).0,expected(&heavy));
        drop(mist);
        heavy.params.diffusion_filter="off".into();
        heavy.params.brightness_ev-=0.1;
        let clear=build(&heavy,true);
        assert_eq!(clear.build_performance().unwrap().maximum_hits,Some(1));
        assert_eq!(clear.pregrain_metrics().spatial_bytes_read,0);
        assert_eq!(read(&clear).0,expected(&heavy));
        drop(clear);
        heavy.params.diffusion_filter="black_pro_mist".into();
        let again=build(&heavy,true);
        assert_eq!(again.build_performance().unwrap().camera_field_hits,Some(1));
        assert_eq!(again.pregrain_metrics().spatial_bytes_read,0);
        assert_eq!(read(&again).0,expected(&heavy));
        drop(again);
        c.params.film_exposure_ev+=0.25;
        let cold=build(&c,true);
        assert_eq!(cold.build_performance().unwrap().camera_field_hits,Some(0));
        assert_eq!(cold.build_performance().unwrap().camera_front_hits,Some(0));
        assert!(cold.pregrain_metrics().spatial_bytes_read>0);
        slot.retire().unwrap();
        assert_eq!(read(&cold).0,expected(&c));
        drop(cold);
        assert!(!slot.active());
        let retired=build(&c,true);
        assert_eq!(retired.build_performance().unwrap().camera_field_hits,None);
        assert!(retired.pregrain_metrics().spatial_bytes_read>0);
        read(&retired);
        // An in-place change cannot hit a resident tile or stale source window.
        fs::OpenOptions::new().write(true).open(&path).unwrap()
            .write_all_at(&f32::NAN.to_le_bytes(),0).unwrap();
        assert!(matches!(retired.render_region(edge,&token),Err(DetailError::InvalidGeometry(_))));
    }

    #[test]
    fn original_grid_adapts_only_inside_the_admitted_area_and_pan_cost() {
        let full=[8192,6144];
        let base=[330,322];
        let view=Rect{x:3396,y:2172,w:1400,h:1800};
        let selected=original_shape(view,full,base,348).unwrap();
        let old=original_cost(view,full,base,349);
        let new=original_cost(view,full,selected,349);
        assert_eq!((old.0,new.0),(35,28));
        assert!(new.1<=old.1 && new.2<=old.2 && new.3<=old.3);
        assert_eq!(selected,original_shape(view,full,base,348).unwrap());
        for (full,base) in [(full,base),([6144,8192],[322,330])] {
            for zoom in 3..=6 {
                let w=full[0]/zoom;
                let h=full[1]/zoom;
                for x in [0,(full[0]-w)/2,full[0]-w] {
                    for y in [0,(full[1]-h)/2,full[1]-h] {
                        let view=Rect{x,y,w,h};
                        let [cw,ch]=original_shape(view,full,base,348).unwrap();
                        assert!((cw+698)*(ch+698)<=(base[0]+698)*(base[1]+698));
                        assert!(cw*ch*100>=base[0]*base[1]*98);
                        let old=original_cost(view,full,base,349);
                        let new=original_cost(view,full,[cw,ch],349);
                        assert!(new.1<=old.1 && new.2<=old.2 && new.3<=old.3);
                        assert!(new.0<old.0 || [cw,ch]==base);
                    }
                }
            }
        }
        // Near-vanishing useful cores cannot turn a viewport into an
        // unbounded sequence of GPU jobs. The exact limit remains usable.
        let narrow=Rect{x:15,y:12,w:16,h:8};
        assert_eq!(original_shape(narrow,full,[1,1],510),Some([1,1]));
        assert!(original_shape(Rect{w:17,..narrow},full,[1,1],510).is_none());
        assert!(original_shape(view,full,[19,19],500).is_none());
    }

    #[test]
    fn original_grid_reuses_overlap_in_all_directions_including_nonfinite_boundaries() {
        let root=root();
        let (path,_)=source(&root.0,65,47);
        let file=File::open(&path).unwrap();
        let fresh=|r|read_rect(&file,65,47,r,&CancellationToken::new()).unwrap();
        let first=Rect{x:20,y:10,w:21,h:16};
        let window=||Some(SourceWindow{rect:first,values:fresh(first)});
        for y in [0,9,10,11,18,25,26,31] {
            for x in [0,8,19,20,21,30,40,41,44] {
                let r=Rect{x,y,..first};
                let prior=window();
                let address=prior.as_ref().unwrap().values.as_ptr();
                let actual=read_window(&file,65,47,r,prior,&CancellationToken::new()).unwrap();
                assert_eq!(actual.as_ptr(),address);
                assert_eq!(actual,fresh(r),"overlap at {x},{y}");
            }
        }
        // Repeated grow/shrink, nested windows with two missing strips,
        // and opposite movement directions above/below a stride crossing.
        let mut previous=window();
        for (x,y,w,h) in [(18,7,28,20),(20,9,15,14),(10,8,35,14),(30,4,10,34),
            (2,1,56,21),(0,0,65,47),(3,0,56,47),(0,0,65,47),(63,45,2,2)] {
            let rect=Rect{x,y,w,h};
            let values=read_window(&file,65,47,rect,previous.take(),&CancellationToken::new()).unwrap();
            assert_eq!(values,fresh(rect),"changing stride {rect:?}");
            previous=Some(SourceWindow{rect,values});
        }
        let edge=Rect{x:12,y:9,w:13,h:12};
        assert_eq!(read_window(&file,65,47,edge,window(),&CancellationToken::new()).unwrap(),fresh(edge));
        let interrupted=CancellationToken::new();
        interrupted.cancel_after_checks(6);
        assert!(matches!(read_window(&file,65,47,first,window(),&interrupted),Err(DetailError::Cancelled)));
        let prev=window();
        let r=Rect{x:21,..first};
        use std::io::{Seek,SeekFrom,Write};
        let mut writer=fs::OpenOptions::new().write(true).open(path).unwrap();
        writer.seek(SeekFrom::Start((((r.y+r.h-1)*65+r.x+r.w)*12-4) as u64)).unwrap();
        writer.write_all(&f32::INFINITY.to_le_bytes()).unwrap();
        assert!(read_window(&file,65,47,r,prev,&CancellationToken::new()).is_err());
    }

    #[test]
    fn original_strip_overlap_validates_and_recycles_two_inputs_until_the_clipped_end() {
        let root=root();
        let (w,h,step)=(2049,171,40);
        let (path,data)=source(&root.0,w,h);
        let file=File::open(path).unwrap();
        let limit=u64::from(w*step);
        let token=CancellationToken::new();
        let (addresses,bytes)=strips::with_reader(strips::Scans::Once,&file,[w,h],limit,&token,|input|input,|reader|{
            let read=reader.unwrap();
            let mut storage=Vec::new();
            let mut addresses=Vec::new();
            for y in (0..h).step_by(step as usize) {
                let rows=step.min(h-y);
                let input=read([0,y,w,rows],storage).unwrap();
                assert!(input.all_finite());
                assert_eq!(&*input,&data[(y*w*3) as usize..((y+rows)*w*3) as usize]);
                addresses.push(input.as_ptr() as usize);
                storage=input.into_pixels();
            }
            addresses
        }).unwrap();
        assert_eq!(bytes,u64::from(w*h)*12);
        assert_ne!(addresses[0],addresses[1]);
        for i in 2..addresses.len() {assert_eq!(addresses[i],addresses[i-2]);}
        assert!(!strips::admitted(24*MIB,true,1024*1024));
        assert!(!strips::admitted(32*MIB,false,1024*1024));
        assert!(!strips::admitted(32*MIB,true,1024*1024+1));
        assert!(!strips::admitted(32*MIB,true,0));
        assert_eq!(strips::admitted(25*MIB,true,1024*1024),!cfg!(feature="resource-audit"));
        let result=strips::with_reader(strips::Scans::Disabled,&file,[w,h],limit,&token,|_|panic!(),|reader|reader.is_none());
        assert_eq!(result.unwrap(),(true,0));
    }

    #[test]
    fn original_strip_highlight_only_restarts_once_after_the_exact_last_row() {
        use spektrafilm_core::pipeline::FrontStripReader;
        use strips::Scans;
        let root=root();
        let (w,h,rows)=(1031,95,37);
        let (path,data)=source(&root.0,w,h);
        let file=File::open(&path).unwrap();
        let limit=u64::from(w*rows);
        let token=CancellationToken::new();
        let first=[0,0,w,rows];
        let consume=|read:&mut FrontStripReader<'_>| {
            let mut storage=Vec::new();
            for y in (0..h).step_by(rows as usize) {
                let n=rows.min(h-y);
                let input=read([0,y,w,n],storage).unwrap();
                assert_eq!(&*input,&data[(y*w*3) as usize..((y+n)*w*3) as usize]);
                storage=input.into_pixels();
            }
        };
        for (mode,count) in [(Scans::Once,1),(Scans::MaximumThenCamera,2)] {
            let loads=AtomicU64::new(0);
            let (_,bytes)=strips::with_reader(mode,&file,[w,h],limit,&token,|input|{
                loads.fetch_add(1,Ordering::SeqCst);
                input
            },|reader|{
                let read=reader.unwrap();
                for _ in 0..count {consume(read);}
            }).unwrap();
            assert_eq!(bytes,u64::from(w*h)*12*count);
            assert_eq!(loads.load(Ordering::SeqCst),u64::from(h.div_ceil(rows))*count);
        }
        for (mode,passes,request,storage) in [
            (Scans::Once,1,first,Vec::new()),
            (Scans::MaximumThenCamera,2,first,Vec::new()),
            (Scans::MaximumThenCamera,1,[0,0,w,rows-1],Vec::new()),
            (Scans::MaximumThenCamera,1,[1,0,w-1,rows],Vec::new()),
            (Scans::MaximumThenCamera,1,[0,rows,w,rows],Vec::new()),
            (Scans::MaximumThenCamera,1,first,vec![0.]),
        ] {
            let result=strips::with_reader(mode,&file,[w,h],limit,&token,|i|i,|reader|{
                let read=reader.unwrap();
                for _ in 0..passes {consume(read);}
                assert!(read(request,storage).is_none());
                assert!(read(first,Vec::new()).is_none());
            });
            assert!(matches!(result,Err(DetailError::InvalidGeometry(_))));
        }
        let early=strips::with_reader(Scans::MaximumThenCamera,&file,[w,h],limit,&token,|i|i,|reader|{
            let read=reader.unwrap();
            assert!(read(first,Vec::new()).is_some());
            assert!(read(first,Vec::new()).is_none());
        });
        assert!(matches!(early,Err(DetailError::InvalidGeometry(_))));
        let stop=CancellationToken::new();
        let cancelled=strips::with_reader(Scans::MaximumThenCamera,&file,[w,h],limit,&stop,|i|i,|reader|{
            let read=reader.unwrap();
            consume(read);
            stop.cancel();
            assert!(read(first,Vec::new()).is_none());
        });
        assert!(matches!(cancelled,Err(DetailError::Cancelled)));
        let error=strips::with_reader(Scans::MaximumThenCamera,&file,[w,h],limit,&token,|i|i,|reader|{
            use std::io::Write;
            let read=reader.unwrap();
            consume(read);
            // Same file length and grid, but no previous finite proof can
            // stand in for validation of the fresh second-pass bytes.
            fs::OpenOptions::new().write(true).open(&path).unwrap()
                .write_all(&f32::INFINITY.to_le_bytes()).unwrap();
            assert!(read(first,Vec::new()).is_none());
            assert!(read(first,Vec::new()).is_none());
        });
        assert!(matches!(error,Err(DetailError::Processing(_))));
    }

    #[test]
    fn original_strip_errors_cancel_and_join_before_reentry() {
        use std::io::{Seek,SeekFrom,Write};
        let root=root();
        let (w,h,rows)=(513,313,151);
        let (path,_)=source(&root.0,w,h);
        let file=File::open(&path).unwrap();
        let limit=u64::from(w*rows);
        let token=CancellationToken::new();
        // Abort with a second read queued. All worker references must have
        // expired when this returns, even if no more strips are requested.
        let cancelled=strips::with_reader(strips::Scans::Once,&file,[w,h],limit,&token,|i|i,|reader|{
            let input=reader.unwrap()([0,0,w,rows],Vec::new()).unwrap();
            assert!(input.all_finite());
            token.cancel();
        });
        assert_eq!(cancelled.unwrap_err(),DetailError::Cancelled);
        let token=CancellationToken::new();
        let malformed=strips::with_reader(strips::Scans::Once,&file,[w,h],limit,&token,|i|i,|reader|{
            let read=reader.unwrap();
            let input=read([0,0,w,rows],Vec::new()).unwrap();
            assert!(read([0,rows+1,w,rows],input.into_pixels()).is_none());
        });
        assert!(matches!(malformed,Err(DetailError::InvalidGeometry(_))));
        // The response is already consumed when the next rectangle has
        // the right row but the wrong shape. Retrying must not block.
        let shape=strips::with_reader(strips::Scans::Once,&file,[w,h],limit,&token,|i|i,|reader|{
            let read=reader.unwrap();
            let input=read([0,0,w,rows],Vec::new()).unwrap();
            assert!(read([0,rows,w,rows-1],input.into_pixels()).is_none());
            assert!(read([0,rows,w,rows],Vec::new()).is_none());
        });
        assert!(matches!(shape,Err(DetailError::InvalidGeometry(_))));
        // No request is pending after the last strip. Reject an extra call
        // without trying to receive from an idle producer.
        let exhausted=strips::with_reader(strips::Scans::Once,&file,[w,h],u64::from(w*h),&token,|i|i,|reader|{
            let read=reader.unwrap();
            let input=read([0,0,w,h],Vec::new()).unwrap();
            assert!(read([0,h,w,1],input.into_pixels()).is_none());
        });
        assert!(matches!(exhausted,Err(DetailError::InvalidGeometry(_))));
        let mut writer=fs::OpenOptions::new().write(true).open(path).unwrap();
        writer.seek(SeekFrom::Start(u64::from(w*rows*2)*12-4)).unwrap();
        writer.write_all(&f32::INFINITY.to_le_bytes()).unwrap();
        let loaded=AtomicU64::new(0);
        let bad=strips::with_reader(strips::Scans::Once,&file,[w,h],limit,&token,|i|{
            loaded.fetch_add(1,Ordering::SeqCst);
            i
        },|reader|{
            let read=reader.unwrap();
            let input=read([0,0,w,rows],Vec::new()).unwrap();
            assert!(read([0,rows,w,rows],input.into_pixels()).is_none());
        });
        assert!(matches!(bad,Err(DetailError::Processing(_))));
        assert_eq!(loaded.load(Ordering::SeqCst),1);
        writer.set_len(u64::from(w*h)*12-1).unwrap();
        let short=strips::with_reader(strips::Scans::Once,&file,[w,h],limit,&token,|_|panic!(),|reader|{
            assert!(reader.unwrap()([0,0,w,rows],Vec::new()).is_none());
        });
        assert!(matches!(short,Err(DetailError::InvalidGeometry(_))));
    }

    #[cfg(unix)]
    #[test]
    fn original_parallel_window_fills_both_gaps_and_checks_the_last_band() {
        use std::io::{Seek,SeekFrom,Write};
        let root=root();
        let (path,_)=source(&root.0,931,799);
        let file=File::open(&path).unwrap();
        let token=CancellationToken::new();
        let first=Rect{x:120,y:51,w:705,h:701};
        let second=Rect{x:100,y:18,w:795,h:716};
        let old=|| Some(SourceWindow{rect:first,values:read_rect(&file,931,799,first,&token).unwrap()});
        let reference=read_rect(&file,931,799,second,&token).unwrap();
        assert_eq!(read_window(&file,931,799,second,old(),&token).unwrap(),reference);
        assert_eq!(read_window(&file,931,799,second,None,&token).unwrap(),reference);
        let cancelled=CancellationToken::new();
        cancelled.cancel_after_checks(350);
        assert!(matches!(read_window(&file,931,799,second,None,&cancelled),Err(DetailError::Cancelled)));
        let prior=old();
        let mut writer=fs::OpenOptions::new().write(true).open(path).unwrap();
        let last=(second.y+second.h-1)*931+second.x+second.w;
        writer.seek(SeekFrom::Start(last as u64*12-4)).unwrap();
        writer.write_all(&f32::NAN.to_le_bytes()).unwrap();
        assert!(matches!(read_window(&file,931,799,second,prior,&token),Err(DetailError::Processing(_))));
    }

    #[test]
    fn original_grid_contiguous_strips_keep_partial_chunks_and_cancellation() {
        let root=root();
        let (path,data)=source(&root.0,2049,105);
        let file=File::open(&path).unwrap();
        let r=Rect{x:0,y:7,w:2049,h:96};
        let got=read_rect(&file,2049,105,r,&CancellationToken::new()).unwrap();
        assert_eq!(got,&data[7*2049*3..103*2049*3]);
        let token=CancellationToken::new();
        token.cancel_after_checks(3);
        assert!(matches!(read_rect(&file,2049,105,r,&token),Err(DetailError::Cancelled)));
    }

    #[cfg(unix)]
    #[test]
    fn original_grid_positional_reads_preserve_cursor_and_cancellation() {
        use std::io::{Seek,SeekFrom};
        let root=root();
        let (path,data)=source(&root.0,61,43);
        let mut file=File::open(&path).unwrap();
        file.seek(SeekFrom::Start(113)).unwrap();
        let r=Rect{x:9,y:8,w:17,h:23};
        let got=read_rect(&file,61,43,r,&CancellationToken::new()).unwrap();
        for row in 0..r.h {
            let start=((r.y+row)*61+r.x)*3;
            assert_eq!(got[row*r.w*3..(row+1)*r.w*3],data[start..start+r.w*3]);
        }
        assert_eq!(file.stream_position().unwrap(),113);
        let interrupted=CancellationToken::new();
        interrupted.cancel_after_checks(5);
        assert!(matches!(read_rect(&file,61,43,r,&interrupted),Err(DetailError::Cancelled)));
        assert_eq!(file.stream_position().unwrap(),113);
        fs::OpenOptions::new().write(true).open(&path).unwrap().set_len(96).unwrap();
        assert!(read_rect(&file,61,43,r,&CancellationToken::new()).is_err());
    }

    #[test]
    fn original_adjacent_shifted_patches_keep_logical_seams_gutters_and_bits() {
        let size=(19,15);
        let token=CancellationToken::new();
        let demand=Rect{x:3,y:2,w:11,h:10};
        let sample=demand.expand(1,size.0,size.1);
        let pixel=|x:usize,y:usize|[x as f32,y as f32,
            if (x+y)%2==0 {-0.} else {f32::from_bits(1)}];
        for [a,b] in [
            [Rect{x:1,y:1,w:6,h:13},Rect{x:7,y:2,w:9,h:10}],
            [Rect{x:3,y:0,w:13,h:5},Rect{x:2,y:5,w:12,h:9}]] {
            let mut cache=Cache::default();
            for k in [a,b] {
                let r=k.expand(1,size.0,size.1);
                let mut values=Vec::new();
                for y in r.y..r.y+r.h {for x in r.x..r.x+r.w {
                    // Poison the interior gutter: no neighbouring logical
                    // pixel may ever be read from this overlap.
                    let internal=if a.y+a.h==b.y {
                        (k==a && y==b.y) || (k==b && y+1==b.y)
                    } else {(k==a && x==b.x) || (k==b && x+1==b.x)};
                    values.extend(if internal {[f32::NAN;3]} else {pixel(x,y)});
                }}
                cache.tiles.insert(k,CachedTile{values,touched:0});
            }
            let pair=cache.adjacent_cores(demand).unwrap();
            assert_eq!(pair,[a,b]);
            let mut output=vec![f32::NAN;sample.w*sample.h*3];
            for k in pair.into_iter().rev() {
                copy_core(&cache.tiles[&k].values,k.expand(1,size.0,size.1),k,demand,sample,&mut output,&token).unwrap();
            }
            for y in 0..sample.h {for x in 0..sample.w {
                let i=(y*sample.w+x)*3;
                let expected=pixel(x+sample.x,y+sample.y);
                for c in 0..3 {assert_eq!(output[i+c].to_bits(),expected[c].to_bits());}
            }}
            let tile=cache.tiles.remove(&b).unwrap();
            assert!(cache.adjacent_cores(demand).is_none());
            cache.tiles.insert(Rect{x:b.x+1,y:b.y+1,..b},tile);
            assert!(cache.adjacent_cores(demand).is_none());
        }
    }

    #[test]
    fn original_continuation_cannot_displace_ready_tiles_or_queued_inputs() {
        let mut cache=Cache{bytes:11<<20,..Default::default()};
        let mut retained=Vec::<f32>::with_capacity(1<<20);
        retained.push(0.);
        let held=RetainedInput::Source(SourceWindow{
            rect:Rect{x:0,y:0,w:1,h:1},values:retained,
        });
        let need=held.bytes();
        assert!(need>=4<<20);
        let limit=cache.bytes+need+(9<<20);
        assert_eq!(cache.spare(limit,6<<20,3<<20),need);
        assert!(cache.spare(limit,6<<20,(3<<20)+4)<need);
        cache.bytes+=3<<20;
        assert_eq!(cache.spare(limit,3<<20,3<<20),need);
        assert_eq!(cache.spare(limit,usize::MAX,1),0);
        assert_eq!(cache.spare(0,1,1),0);
    }

    #[test]
    fn original_work_counts_evictions_once_and_shares_cache_partitions() {
        let mut p=DetailPerformance::default();
        let w=crate::wide_preview::Work{film_log_blocks:2,box_hit_pixels:201,
            box_evictions:3,film_log_evictions:1,continuation_hit_pixels:120,
            box_cache_bytes:32<<20,film_log_cache_bytes:16<<20,..Default::default()};
        p.record_log(&w);
        p.record_log(&w);
        assert_eq!(p.film_log_blocks,Some(4));
        assert_eq!(p.box_hit_pixels,Some(402));
        assert_eq!(p.box_evictions,Some(6));
        assert_eq!(p.film_log_evictions,Some(2));
        assert_eq!(p.continuation_hit_pixels,Some(240));
        assert_eq!(p.box_cache_bytes,Some(32<<20));
        assert_eq!(p.film_log_cache_bytes,Some(16<<20));
        let json=serde_json::to_value(p).unwrap();
        assert_eq!(json["boxCacheBytes"],32<<20);
        assert_eq!(json["filmLogEvictions"],2);
    }

    #[test]
    fn original_grid_gutter_ownership_is_complete_at_every_crop_and_order() {
        let token=CancellationToken::new();
        let (w,h,cw,ch)=(11usize,8usize,4usize,3usize);
        for y in 0..h {for x in 0..w {for bottom in y+1..=h {for right in x+1..=w {
            let request=Rect{x,y,w:right-x,h:bottom-y};
            let sample=request.expand(1,w,h);
            let mut output=vec![f32::NAN;sample.w*sample.h*3];
            // Give every cell a distinct label, including the overlaps.
            // Reverse order detects an earlier gutter overwriting a later core.
            for cy in (y/ch..=(bottom-1)/ch).rev() {for cx in (x/cw..=(right-1)/cw).rev() {
                let cell=Rect{x:cx*cw,y:cy*ch,w:cw.min(w-cx*cw),h:ch.min(h-cy*ch)};
                let payload=cell.expand(1,w,h);
                let mut values=Vec::new();
                for py in payload.y..payload.y+payload.h {for px in payload.x..payload.x+payload.w {
                    values.extend([px as f32,py as f32,(cy*10+cx) as f32]);
                }}
                copy_core(&values,payload,cell,request,sample,&mut output,&token).unwrap();
            }}
            for row in 0..sample.h {for col in 0..sample.w {
                let px=sample.x+col;
                let py=sample.y+row;
                let owner=(py.clamp(y,bottom-1)/ch)*10+px.clamp(x,right-1)/cw;
                let offset=(row*sample.w+col)*3;
                assert_eq!(output[offset..offset+3],[px as f32,py as f32,owner as f32]);
            }}
        }}}}
    }

    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_patch_50mp_stream_matches_serial_field_and_center() {
        use std::io::{Seek,SeekFrom,Write};
        let root=root();
        let (w,h)=(6144u32,8192u32);
        let size=u64::from(w)*u64::from(h)*12;
        let path=root.0.join("portrait.f32le");
        let mut file=File::create(&path).unwrap();
        file.set_len(size).unwrap();
        // Distinguish every row, including the clipped right/bottom boxes,
        // and vary the colors and luminance across the actual center proof.
        for y in 0..h {
            let n=if (3840..4352).contains(&y) {512} else {1};
            let x=if n==512 {2816} else {if y%2==0 {0} else {w-1}};
            file.seek(SeekFrom::Start(u64::from(y*w+x)*12)).unwrap();
            for i in 0..n {
                for value in [(y%51) as f32*0.01,0.3,(i%113) as f32*0.02] {
                    file.write_all(&value.to_le_bytes()).unwrap();
                }
            }
        }
        drop(file);
        let token=CancellationToken::new();
        let mut c=original_config(w,h);
        c.params=MobileParams::default();
        c.params.diffusion_filter="black_pro_mist".into();
        c.initial_region=Some(Rect{x:2372,y:3196,w:1400,h:1800});
        let mut expected=None;
        for patches in [false,true] {
            c.original_patch_only=patches;
            c.memory_budget_bytes=if patches {551*MIB} else {672*MIB};
            let ctx=DetailContext::build(c.clone(),&data_dir(),&path,&root.0,&token).unwrap();
            let gpu=ctx.gpu.as_ref().unwrap();
            let camera=gpu.fields.camera.as_ref().unwrap();
            let active=patches && !cfg!(feature="resource-audit")
                && std::thread::available_parallelism().is_ok_and(|n|n.get()>=4);
            assert_eq!(gpu.streamed_bytes,if active {size} else {0});
            assert_eq!(gpu.metrics.spatial_bytes_read,size);
            let proof=ctx.original_grid().unwrap().proof_rect;
            let pixels=ctx.render_region(proof,&token).unwrap();
            let bits=|v:&[f32]|v.iter().map(|x|x.to_bits()).collect::<Vec<_>>();
            let result=(proof,bits(&camera.field),bits(&pixels.rgb));
            if let Some(reference)=expected.take() {
                assert!(reference==result,"camera field or center changed");
            } else {expected=Some(result);}
            eprintln!("PORTRAIT_50MP patches={patches} streamed={} d={} field_ms={:?} proof_ms={:?}",
                gpu.streamed_bytes,camera.d,gpu.performance.global_fields_ms,gpu.performance.proof_tile_ms);
        }
    }

    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_grid_50mp_mist_matches_packed_and_reuses_proof() {
        use std::io::{Seek,SeekFrom,Write};
        let root=root();
        let (w,h)=(8192u32,6144u32);
        // Sparse backing file: exercise true full-grid pitch and camera
        // reduction without holding a 576 MiB fixture in the test process.
        let path=root.0.join("sensor.f32le");
        {
            let mut file=File::create(&path).unwrap();
            file.set_len(u64::from(w)*u64::from(h)*12).unwrap();
            let mut row=Vec::with_capacity(3072*12);
            for y in 2048..4096 {
                row.clear();
                for x in 2560..5632 {
                    for value in [0.01+(x%127) as f32*0.008,0.1+(y%91) as f32*0.004,
                        if x==4096 && y==3072 {6.} else {0.24+((3*x+y)%17) as f32*0.086}] {
                        row.extend_from_slice(&value.to_le_bytes());
                    }
                }
                file.seek(SeekFrom::Start((y as u64*u64::from(w)+2560)*12)).unwrap();
                file.write_all(&row).unwrap();
            }
        }
        let token=CancellationToken::new();
        let mut c=original_config(w,h);
        c.params=MobileParams::default();
        c.params.diffusion_filter="black_pro_mist".into();
        c.initial_region=Some(Rect{x:3396,y:2172,w:1400,h:1800});
        let ctx=DetailContext::build(c,&data_dir(),&path,&root.0,&token).unwrap();
        let grid=ctx.original_grid().unwrap();
        let json=serde_json::to_value(grid).unwrap();
        let proof=grid.proof_rect;
        assert_eq!(json["coreWidth"],proof.w);
        assert_eq!(json["coreHeight"],proof.h);
        assert_eq!(json["proofRect"]["x"],proof.x);
        assert_eq!(json["proofRect"]["y"],proof.y);
        assert_eq!(json["halo"],grid.halo);
        assert_eq!(json["flexiblePatch"],true);
        assert!(proof.x<=4096 && 4096<proof.x+proof.w && proof.y<=3072 && 3072<proof.y+proof.h);
        let gpu=ctx.gpu.as_ref().unwrap();
        assert!(gpu.fields.camera.is_some());
        let read=|r:Rect| {
            let sample=r.expand(1,w as usize,h as usize);
            let mut pixels=vec![f32::NAN;sample.w*sample.h*3];
            let stats=ctx.render_region_into_measured(r,&mut pixels,&token).unwrap().unwrap();
            assert!(pixels.iter().all(|v|v.is_finite()));
            (pixels,stats)
        };
        let scratch_bytes=|| gpu.cache.lock().unwrap().scratch.as_ref().map_or(0, |s|s.bytes());
        let reserved=5*12*gpu.expanded_pixel_limit as u64+192*1024;
        let staged=scratch_bytes();
        if !cfg!(feature="resource-audit") {assert!((1..=reserved).contains(&staged));}
        let before=gpu.backend.thread_submits();
        let (warm,stats)=read(proof);
        assert_eq!((stats.tile_cache_hits,stats.tile_cache_misses,stats.gpu_submit_delta),(Some(1),Some(0),Some(0)));
        let (_,sub)=read(Rect{x:proof.x+proof.w-1,y:proof.y,w:1,h:proof.h});
        assert_eq!(sub.gpu_submit_delta,Some(0));
        assert_eq!(gpu.backend.thread_submits(),before);
        let payload=gpu.payload(proof);
        let outer=payload.expand(grid.halo,w as usize,h as usize);
        assert!(outer.w*outer.h<=1024*1024);
        let input=read_rect(&gpu.source,w as usize,h as usize,outer,&token).unwrap();
        let packed=ctx.pipe.process_gpu_preview_tile_f32_controlled(&input,outer.w as u32,outer.h as u32,
            TileContext{full_width:w,full_height:h,x:outer.x as u32,y:outer.y as u32},
            gpu.backend,Some(&gpu.fields),||true).unwrap();
        let old_submits=gpu.backend.thread_submits()-before;
        for y in 0..payload.h {
            let offset=((payload.y+y-outer.y)*outer.w+payload.x-outer.x)*3;
            for x in 0..payload.w*3 {
                assert_eq!(warm[y*payload.w*3+x].to_bits(),(packed.data[offset+x] as f32).to_bits(),
                    "packed/preview mismatch at row {y}, channel {x}");
            }
        }
        assert_eq!(scratch_bytes(),staged);
        ctx.clear_cache().unwrap();
        assert_eq!(scratch_bytes(),0);
        let (cold,stats)=read(proof);
        if !cfg!(feature="resource-audit") {assert!((1..=reserved).contains(&scratch_bytes()));}
        assert_eq!(cold,warm);
        assert_eq!(stats.tile_cache_misses,Some(1));
        let new_submits=stats.gpu_submit_delta.unwrap();
        eprintln!("ORIGINAL_GRID_50MP core={}x{} halo={} packed={} preview={} ms={:?}",
            proof.w,proof.h,grid.halo,old_submits,new_submits,stats.chain_ms);
        // Change the source alignment independently of the new grid: the
        // overlapping interior must keep the same phase for optical grids,
        // grain RNG, camera diffusion and compact finish.
        let shifted=Rect{x:outer.x+25,y:outer.y+19,..outer};
        let shifted_input=read_rect(&gpu.source,w as usize,h as usize,shifted,&token).unwrap();
        let shifted_image=ctx.pipe.process_gpu_preview_tile_f32_controlled(&shifted_input,shifted.w as u32,shifted.h as u32,
            TileContext{full_width:w,full_height:h,x:shifted.x as u32,y:shifted.y as u32},
            gpu.backend,Some(&gpu.fields),||true).unwrap();
        for y in 19..payload.h {
            let offset=((payload.y+y-shifted.y)*shifted.w+payload.x+25-shifted.x)*3;
            for x in 0..(payload.w-25)*3 {
                assert_eq!(warm[(y*payload.w+25)*3+x].to_bits(),(shifted_image.data[offset+x] as f32).to_bits(),
                    "grid-phase mismatch at row {y}, channel {x}");
            }
        }
        // A moved, slightly wider cell crosses both canonical boundaries.
        // Its full gutter and overlapping scientific pixels must retain the
        // original phase, and a clipped repeat must use the same cached patch.
        let moved=Rect{x:proof.x+25,y:proof.y+19,w:proof.w+1,h:proof.h-2};
        assert!(gpu.single_patch(moved));
        assert!(!gpu.single_patch(Rect{w:512,h:512,..moved}));
        let interrupted=CancellationToken::new();
        interrupted.cancel_after_checks(15);
        let prior=gpu.backend.thread_submits();
        assert!(matches!(ctx.render_region(moved,&interrupted),Err(DetailError::Cancelled)));
        assert_eq!(gpu.backend.thread_submits(),prior);
        assert_eq!(scratch_bytes(),0);
        let (pixels,stats)=read(moved);
        assert_eq!((stats.tile_cache_hits,stats.tile_cache_misses),(Some(0),Some(1)));
        let sample=gpu.payload(moved);
        for y in 19..payload.h {
            let src=(y*payload.w+25)*3;
            let dst=(y-19)*sample.w*3;
            let n=(payload.w-25)*3;
            assert_eq!(warm[src..src+n],pixels[dst..dst+n]);
        }
        let clipped=Rect{x:moved.x+1,w:moved.w-1,..moved};
        let (smaller,stats)=read(clipped);
        assert_eq!((stats.tile_cache_hits,stats.gpu_submit_delta),(Some(1),Some(0)));
        for (src,dst) in pixels.chunks_exact(sample.w*3).zip(smaller.chunks_exact((sample.w-1)*3)) {
            assert_eq!(&src[3..],dst);
        }
        // A smaller cache miss on another worker may reuse only completed
        // storage. Compare its overlapping rows, including the new gutters.
        let next=Rect{x:moved.x+11,y:moved.y+9,w:moved.w-3,h:moved.h-4};
        let (later,stats)=std::thread::scope(|s|s.spawn(||read(next)).join().unwrap());
        assert_eq!((stats.tile_cache_hits,stats.tile_cache_misses),(Some(0),Some(1)));
        if !cfg!(feature="resource-audit") {assert!((1..=reserved).contains(&scratch_bytes()));}
        for (src,dst) in pixels.chunks_exact(sample.w*3).skip(9).zip(later.chunks_exact((next.w+2)*3)) {
            assert_eq!(&src[33..],&dst[..src.len()-33]);
        }
        if !cfg!(feature="resource-audit") {
            assert!(grid.expanded_pixel_limit>1024*1024, "small proof must authorize the accelerated path");
            assert_eq!(json["expandedPixelLimit"],grid.expanded_pixel_limit);
            let border=2*(grid.halo+1);
            let side=grid.expanded_pixel_limit.isqrt()-border;
            let large=Rect{w:side,h:side,..proof};
            assert!(gpu.single_patch(large));
            assert!(!gpu.single_patch(Rect{w:side+1,h:side+1,..large}));
            let (expanded,stats)=read(large);
            assert_eq!(stats.tile_cache_misses,Some(1));
            for (a,b) in warm.chunks_exact(payload.w*3).zip(expanded.chunks_exact((side+2)*3)) {
                assert_eq!(a,&b[..a.len()]);
            }
            assert!((1..=reserved).contains(&scratch_bytes()));
            // A larger completed slot must be safe for a subsequent smaller patch.
            let (small,stats)=read(Rect{x:proof.x-13,y:proof.y-9,..proof});
            assert_eq!(stats.tile_cache_misses,Some(1));
            for (a,b) in warm.chunks_exact(payload.w*3).zip(small.chunks_exact(payload.w*3).skip(9)) {
                assert_eq!(&a[..a.len()-39],&b[39..]);
            }
        }
        let mut tiny=Cache::default();
        let pixel=|x|Rect{x,y:0,w:1,h:1};
        for i in 0..=MAX_CACHE_ENTRIES {gpu.insert(&mut tiny,pixel(i),vec![0.;3]);}
        assert_eq!(tiny.tiles.len(),MAX_CACHE_ENTRIES);
        assert!(!tiny.tiles.contains_key(&pixel(0)));
        assert!(tiny.tiles.contains_key(&pixel(MAX_CACHE_ENTRIES)));
        assert!(new_submits>0 && new_submits<=old_submits);
    }

    #[test]
    fn original_patch_stays_inside_gpu_binding_and_prepaid_memory() {
        use crate::gpu_export::original_patch_budget;
        for fields in [0,14<<20,32<<20,80<<20] {
            let (pixels,estimate)=original_patch_budget(512,128<<20,fields).unwrap();
            assert!((1024*1024+1..=1_310_720).contains(&pixels));
            assert_eq!(estimate,(96<<20)+fields+pixels as u64*(crate::adreno::BAND_BYTES_PER_PIXEL+60));
            assert!(estimate<=512<<20);
        }
        for (mib,binding,fields) in [(513,128<<20,0),(384,128<<20,0),(512,12<<20,0),
            (512,128<<20,85<<20),(512,u64::MAX,u64::MAX)] {
            assert_eq!(original_patch_budget(mib,binding,fields),None);
        }
    }

    #[test]
    fn original_patch_only_reserves_one_guttered_output_and_checks_each_call() {
        let mut c = original_config(6144, 8192);
        // This hint fills the original 4.5 Mi-pixel allowance exactly, with clipped gutters.
        let viewport = Rect { x: 0, y: 0, w: 2303, h: 2047 };
        c.initial_region = Some(viewport);
        let legacy = DetailContext::preflight(&c).unwrap();
        assert!(!legacy.original_patch_only);
        assert_eq!(legacy.peak_reserved_bytes, (512 + 32 + 108) * MIB + 128 * 1024);
        assert!(legacy.region_sample(viewport, 6144, 8192).is_ok());

        c.original_patch_only = true;
        assert_eq!(execution_budget(&c, &legacy), None);
        for (budget, execution) in [(478, 439), (512, 473), (551, 512)] {
            c.memory_budget_bytes = budget * MIB;
            let plan = DetailContext::preflight(&c).unwrap();
            assert_eq!(serde_json::to_value(&plan).unwrap()["originalPatchOnly"], true);
            assert_eq!(execution_budget(&c, &plan), Some(execution as u32));
            assert_eq!(plan.peak_reserved_bytes, (execution + 32) * MIB + 514*514*24 + 128*1024);
            assert!(plan.peak_reserved_bytes <= c.memory_budget_bytes);
            let sample = |r| plan.region_sample(r, 6144, 8192);
            for (x,y,edge) in [(1,1,514), (0,0,513), (5632,7680,513)] {
                let s = sample(Rect { x, y, w: 512, h: 512 }).unwrap();
                assert_eq!((s.w, s.h), (edge, edge));
            }
            // A clipped 513-pixel core would still fit the padded buffer on one axis.
            for invalid in [viewport, Rect {x:0, y:0, w:513, h:1}, Rect {x:0, y:0, w:1, h:513},
                Rect {x:5633, y:7680, w:512, h:512}] {
                assert!(sample(invalid).is_err());
            }
        }
        c.initial_region = Some(Rect { x: 1, ..viewport });
        assert!(DetailContext::preflight(&c).is_err());
        c.initial_region = Some(viewport);
        c.region_output = false;
        assert!(DetailContext::preflight(&c).is_err());
    }

    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_patch_only_matches_existing_edges_and_rejects_oversize() {
        let root = root();
        let (w, h) = (1601, 337);
        let (path, _) = source(&root.0, w, h);
        let token = CancellationToken::new();
        let mut c = original_config(w, h);
        c.initial_region = Some(Rect {x:0, y:0, w:1601, h:337});
        let edge = Rect {x:1089, y:0, w:512, h:337};
        let expected = {
            let legacy = DetailContext::build(c.clone(), &data_dir(), &path, &root.0, &token).unwrap();
            legacy.render_region(edge, &token).unwrap()
        };
        c.original_patch_only = true;
        c.memory_budget_bytes = 478 * MIB;
        let ctx = DetailContext::build(c, &data_dir(), &path, &root.0, &token).unwrap();
        let bad = Rect {x:1088, w:513, ..edge};
        let before = ctx.gpu.as_ref().unwrap().backend.thread_submits();
        assert!(matches!(ctx.render_region(bad, &token), Err(DetailError::InvalidGeometry(_))));
        assert_eq!(ctx.gpu.as_ref().unwrap().backend.thread_submits(), before);
        let actual = ctx.render_region(edge, &token).unwrap();
        assert_eq!(actual.identity, expected.identity);
        assert_eq!(actual.sample_rect, expected.sample_rect);
        assert_eq!(actual.rgb, expected.rgb);
    }

    #[test]
    fn original_grid_12mp_24mp_50mp_are_gpu_only_and_viewport_bounded() {
        for (w, h) in [(4032, 3024), (6000, 4000), (8192, 6144)] {
            let c = original_config(w, h);
            let plan = DetailContext::preflight(&c).unwrap();
            assert!(plan.gpu_attempt && plan.region_output);
            assert_eq!(plan.cpu_peak_reserved_bytes, 0);
            assert_eq!(plan.disk_reserved_bytes, 0);
            assert!(plan.peak_reserved_bytes <= c.memory_budget_bytes);
            assert_eq!(execution_budget(&c, &plan), Some(512));
            let mut bad = c.clone();
            bad.original_grid = false;
            assert!(DetailContext::preflight(&bad).is_err());
            bad = c.clone();
            bad.params.preview_metering = None;
            assert!(DetailContext::preflight(&bad).is_err());
            bad = c.clone();
            bad.gpu_attempt = false;
            assert!(DetailContext::preflight(&bad).is_err());
            bad = c.clone();
            bad.initial_region = None;
            assert!(DetailContext::preflight(&bad).is_err());
            // The core fits exactly, but it must leave room for the sampling gutter.
            bad.initial_region = Some(Rect { x: 10, y: 10, w: 2304, h: 2048 });
            assert!(DetailContext::preflight(&bad).is_err());
            bad = c.clone();
            bad.memory_budget_bytes = 128 * MIB;
            assert!(DetailContext::preflight(&bad).is_err());
        }
        let mut wide = original_config(8192, 6144);
        wide.initial_region = Some(Rect {x: 1, y: 0, w: 4095, h: 1});
        assert!(DetailContext::preflight(&wide).is_err());
        wide.initial_region = Some(Rect {x: 1, y: 0, w: 4094, h: 1});
        assert!(DetailContext::preflight(&wide).is_ok());
        let mut nested = original_config(4032, 3024);
        nested.params.zoom_refinement_edge=Some(3072);
        nested.params.memory_budget_mi_b=1024;
        assert!(DetailContext::preflight(&nested).is_err());
        for (w,h,halo,budget) in [(4032,3024,150,512),(6000,4000,250,512),(8192,6144,348,512)] {
            let tile=crate::gpu_export::original_tile_plan(w,h,halo,budget,128<<20,32<<20).unwrap();
            let pixels=u64::from(tile.expanded_width)*u64::from(tile.expanded_rows);
            assert!(pixels<=crate::gpu_export::ZOOM_DISPATCH_PIXELS);
            assert!(tile.estimated_bytes<=u64::from(budget)<<20);
            assert!(tile.estimated_bytes>=(128<<20)+pixels*(crate::adreno::BAND_BYTES_PER_PIXEL+60));
        }
        assert!(crate::gpu_export::original_tile_plan(4032,3024,105,768,128<<20,0).is_err());
        assert!(DetailContext::preflight(&original_config(30_001, 100)).is_err());
        assert!(DetailContext::preflight(&original_config(16_384, 12_288)).is_err());
    }

    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_original_grid_matches_whole_preview_at_seams_and_corners() {
        let root = root();
        let (w, h) = (1601, 337);
        let (path, input) = source(&root.0, w, h);
        let token = CancellationToken::new();
        let mut c = original_config(w, h);
        c.params.print_diffusion_filter = "black_pro_mist".into();
        c.params.scan_blur = 0.5;
        c.params.scan_sharpen_amount = 0.3;
        c.params.scan_glare_percent = 0.7;
        // This fits exactly one full logical cell, including the clipped vertical gutter.
        c.stage_cache_bytes=514*h as usize*12;
        let ctx = DetailContext::build(c.clone(), &data_dir(), &path, &root.0, &token).unwrap();
        assert_eq!(ctx.identity().algorithm, ORIGINAL_ALGORITHM);
        assert_eq!(ctx.metered_ev(), Some(1.25));
        assert!(!ctx._root.0.join("source.f32le").exists());
        fs::remove_file(path).unwrap(); // borrowed descriptor outlives the source name
        let gpu = ctx.gpu.as_ref().unwrap();
        let full = ctx.pipe.process_gpu_preview_tile_f32_controlled(&input, w, h,
            TileContext {full_width: w, full_height: h, x: 0, y: 0},
            gpu.backend, Some(&gpu.fields), || true).unwrap();
        let grid=ctx.original_grid().unwrap();
        let proof=grid.proof_rect;
        assert!(proof.x>0);
        // One-cell cache: an earlier miss must not evict a later hit before use.
        let crossing=Rect{x:proof.x-1,y:proof.y,w:proof.w+1,h:proof.h};
        let sample=crossing.expand(1,w as usize,h as usize);
        let mut out=vec![0.;sample.w*sample.h*3];
        let stats=ctx.render_region_into_measured(crossing,&mut out,&token).unwrap().unwrap();
        assert_eq!((stats.tile_cache_hits,stats.tile_cache_misses),(Some(1),Some(1)));
        assert!(ctx.cache_bytes().unwrap()<=c.stage_cache_bytes);
        let interrupted=CancellationToken::new();
        interrupted.cancel_after_checks(15);
        let submissions=gpu.backend.thread_submits();
        assert!(matches!(ctx.render_region(proof,&interrupted),Err(DetailError::Cancelled)));
        assert_eq!(gpu.backend.thread_submits(),submissions);
        let mut max = 0f32;
        for rect in [crossing, proof, c.initial_region.unwrap(), Rect{x:790,y:154,w:266,h:35},
            Rect{x:0,y:0,w:32,h:16}, Rect{x:1580,y:320,w:21,h:17}] {
            let roi = ctx.render_region(rect, &token).unwrap();
            let s = roi.sample_rect;
            for y in 0..s.h {
                for x in 0..s.w {
                    let begin=((s.y+y)*w as usize+s.x+x)*3;
                    let p = &full.data[begin..begin+3];
                    let expected = spektrafilm_core::output_color::to_linear_srgb(
                        [p[0] as f64,p[1] as f64,p[2] as f64], &ctx.pipe.params.io.output_color_space);
                    for (i, value) in expected.iter().enumerate() {
                        let linear = (*value * 2f64.powf(c.params.brightness_ev)) as f32;
                        max = max.max((linear-roi.rgb[(y*s.w+x)*3+i]).abs());
                    }
                }
            }
        }
        eprintln!("ORIGINAL_PREVIEW_GRID max={max} submits={}",ctx.backend_info().gpu_batches);
        assert!(max < 2e-4, "Original GPU ROI/global mismatch: {max}");
        token.cancel();
        assert!(matches!(ctx.render_region(c.initial_region.unwrap(),&token),Err(DetailError::Cancelled)));
    }

    #[test]
    fn original_late_proof_respects_final_gesture_cell_and_admitted_edges() {
        let token=CancellationToken::new();
        let target=token.clone();
        let view=Rect{x:315,y:288,w:1400,h:1801};
        let plan=|enabled|late_proof_cell((1,2),Some(view),[8192,6144],[384,256],&token,enabled).unwrap();
        let pick=|enabled|plan(enabled).0;
        assert_eq!(pick(true),(1,2));
        for (x,y) in [(0,0),(383,255),(384,256),(8191,6143),(5500,2788)] {
            target.update_proof_center(Some((x,y)));
            assert_eq!(pick(false),(1,2));
            assert_eq!(pick(true),(x as usize/384,y as usize/256));
            assert_eq!(plan(false).1,Some(view));
            crate::preview_experiment::with_mask(63,||assert_eq!(plan(true).1,Some(view)));
            let adjusted=plan(true).1.unwrap();
            assert_eq!((adjusted.w,adjusted.h),(view.w,view.h));
            assert!(adjusted.valid(8192,6144));
            assert!((adjusted.x..adjusted.x+view.w).contains(&(x as usize)));
            assert!((adjusted.y..adjusted.y+view.h).contains(&(y as usize)));
        }
        for bad in [None,Some((8192,1)),Some((1,6144))] {
            target.update_proof_center(bad);
            assert_eq!(plan(true),((1,2),Some(view)));
        }
        target.update_proof_center(Some((0,0)));
        token.cancel();
        assert_eq!(pick(true),(1,2));
    }

    #[test]
    fn proof_hint_selects_an_intersecting_canonical_cell_and_preserves_default() {
        assert_eq!(initial_cell(None,1152,1536,256,256).unwrap(),(0,0));
        for r in [Rect{x:700,y:800,w:1,h:1},Rect{x:1024,y:1280,w:128,h:256},
            Rect{x:250,y:250,w:20,h:20},Rect{x:0,y:0,w:1152,h:1536}] {
            let (x,y)=initial_cell(Some(r),1152,1536,256,256).unwrap();
            assert!(x*256<r.x+r.w && (x+1)*256>r.x);
            assert!(y*256<r.y+r.h && (y+1)*256>r.y);
        }
        assert_eq!(initial_cell(Some(Rect{x:1100,y:1500,w:52,h:36}),1152,1536,128,192).unwrap(),(8,7));
        assert!(initial_cell(Some(Rect{x:usize::MAX,y:0,w:1,h:1}),1152,1536,256,256).is_err());
        assert!(initial_cell(None,1152,1536,0,256).is_err());
    }

    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_initial_region_reuses_proof_without_changing_identity_or_pixels() {
        let r=root();let (w,h)=(383,271);let(path,input)=source(&r.0,w,h);let token=CancellationToken::new();
        let c=config(w,h);let baseline=DetailContext::build(c.clone(),&data_dir(),&path,&r.0,&token).unwrap();
        assert_eq!(baseline.backend_info().actual_backend,"wgpu");
        let base=baseline.gpu.as_ref().unwrap();
        assert!(base.cache.lock().unwrap().tiles.contains_key(&base.core(0,0)));
        let region=Rect{x:260,y:260,w:10,h:10};let sample=region.expand(1,w as usize,h as usize);
        let mut hinted_config=c.clone();hinted_config.initial_region=Some(region);
        let hinted=DetailContext::build(hinted_config.clone(),&data_dir(),&path,&r.0,&token).unwrap();
        assert_eq!(hinted.backend_info().actual_backend,"wgpu");
        assert_eq!(baseline.identity(),hinted.identity());
        let gpu=hinted.gpu.as_ref().unwrap();
        assert!(gpu.cache.lock().unwrap().tiles.contains_key(&gpu.core(1,1)));
        let before=gpu.backend.thread_submits();let mut got=vec![0.;sample.w*sample.h*3];
        let warm=hinted.render_region_into_measured(region,&mut got,&token).unwrap().unwrap();
        assert_eq!(gpu.backend.thread_submits(),before);
        assert_eq!((warm.tile_cache_hits,warm.tile_cache_misses,warm.gpu_submit_delta),(Some(1),Some(0),Some(0)));
        assert_eq!((warm.source_read_ms,warm.chain_ms),(Some(0.),Some(0.)));
        let mut expected=vec![0.;got.len()];
        let cold=baseline.render_region_into_measured(region,&mut expected,&token).unwrap().unwrap();
        assert_eq!(cold.tile_cache_misses,Some(1));assert!(cold.gpu_submit_delta.unwrap()>0);
        assert_eq!(got,expected);
        assert_eq!(crate::mobile::linear_srgb_to_rgba8(&got),crate::mobile::linear_srgb_to_rgba8(&expected));
        for v in [cold.source_read_ms,cold.chain_ms,cold.result_copy_ms] {assert!(v.unwrap().is_finite() && v.unwrap()>=0.);}
        let build=hinted.build_performance().unwrap();
        assert!(build.gpu_submit_delta.unwrap()>0);
        for v in [build.profile_prepare_ms,build.pipeline_prepare_ms,build.global_fields_ms,build.proof_tile_ms] {
            assert!(v.unwrap().is_finite() && v.unwrap()>=0.);
        }
        // A rejected operation returns no metrics/output proof; the next hit is still per-call zero.
        let cancelled=CancellationToken::new();cancelled.cancel();
        assert!(matches!(hinted.render_region_into_measured(region,&mut got,&cancelled),Err(DetailError::Cancelled)));
        // A cancelled real chain on this same worker has actual, unreported submits.
        // A later successful region must not inherit those submits as its own delta.
        let previous=gpu.backend.thread_submits();
        let partial=hinted.pipe.process_gpu_resident_tile_f32_controlled(&input,w,h,
            TileContext{full_width:w,full_height:h,x:0,y:0},gpu.backend,Some(&gpu.fields),
            ||gpu.backend.thread_submits()==previous);
        assert!(partial.is_none());assert!(gpu.backend.thread_submits()>previous);
        assert!(gpu.backend.is_healthy());assert!(!gpu.backend.completion_uncertain());
        let next=hinted.render_region_into_measured(region,&mut got,&token).unwrap().unwrap();
        assert_eq!(next.gpu_submit_delta,Some(0));assert_eq!(next.tile_cache_hits,Some(1));
        drop(hinted);drop(baseline);
        assert!(matches!(DetailContext::build(hinted_config,&data_dir(),&path,&r.0,&cancelled),Err(DetailError::Cancelled)));
        assert_eq!(fs::read_dir(&r.0).unwrap().count(),1);
    }
    #[test]
    fn gpu_algorithm_tracks_resident_model_identity() {
        assert!(ALGORITHM.ends_with(spektrafilm_gpu::RESIDENT_APPROXIMATION_VERSION));
    }
    #[test]
    fn gpu_reservation_keeps_output_cache_fields_and_fixed_reserve() {
        for region in [false,true] {for (w,h) in [(32,24),(383,271),(1536,1024)] {
            let mut c=config(w,h);c.region_output=region;
            let p=DetailContext::preflight(&c).unwrap();let b=execution_budget(&c,&p).unwrap();
            let output=if region {w as usize*h as usize*16+128*1024} else {(CELL+2)*(CELL+2)*16+128*1024};
            assert!(b>=128);assert!(b as usize*MIB+output+p.stage_cache_bytes+p.spectrum_cache_bytes<=p.peak_reserved_bytes);
            assert!(p.peak_reserved_bytes<=c.memory_budget_bytes);
            let tight=ResourcePlan{peak_reserved_bytes:output+p.stage_cache_bytes+p.spectrum_cache_bytes+127*MIB,..p.clone()};
            assert!(execution_budget(&c,&tight).is_none());
            let admitted=crate::gpu_export::tile_plan(w,h,13,b,128*MIB as u64,7*MIB as u64).unwrap();
            assert!(admitted.estimated_bytes>=96*MIB as u64+7*MIB as u64+
                admitted.expanded_width as u64*admitted.expanded_rows as u64*crate::adreno::BAND_BYTES_PER_PIXEL);
        }}
    }
    #[test]
    fn full_grid_and_diffusion_field_upper_bound_is_actually_prepaid() {
        let mut c=config(383,271);
        c.params.diffusion_filter="black_pro_mist".into();
        c.params.print_diffusion_filter="black_pro_mist".into();c.params.highlight_boost_ev=1.;
        let plan=DetailContext::preflight(&c).unwrap();
        assert!(plan.gpu_attempt);let budget=execution_budget(&c,&plan).unwrap();
        assert!(budget>128,"dual global fields cannot fit the old 128 MiB envelope");
        let fields=super::super::planned_gpu_field_bytes(&c).unwrap();
        let full_bound=96*MIB+383*271*crate::adreno::BAND_BYTES_PER_PIXEL as usize+fields;
        assert!(plan.gpu_execution_budget_bytes>=full_bound);
        assert!(plan.peak_reserved_bytes<c.memory_budget_bytes,"do not prepay the whole 512 MiB cap blindly");
        // A full-grid expanded allocation bounds every possible halo, so this
        // case must fit regardless of stock-specific composed halo length.
        let tile=crate::gpu_export::tile_plan(c.width,c.height,u32::MAX,budget,
            128*MIB as u64,fields as u64).unwrap();
        assert!(tile.whole);assert!(tile.estimated_bytes<=plan.gpu_execution_budget_bytes as u64);
        // Planning uses the exact same actual small-field dimensions as the
        // runtime pipeline, not a separate strength/downsample approximation.
        let film=spektrafilm_core::profile::load_profile_by_name(&data_dir(),&c.params.film_stock).unwrap();
        let paper=spektrafilm_core::profile::load_profile_by_name(&data_dir(),&c.params.paper_stock).unwrap();
        let mut params=c.params.preview_runtime_for_film(&film);
        params.camera.pixel_size_um_override=Some(params.camera.film_format_mm*1000./c.width.max(c.height) as f32);
        let pipe=Pipeline::new_with_spectral(film,paper,params,&data_dir()).unwrap();
        assert_eq!(fields as u64,pipe.gpu_diffusion_working_bytes(c.width,c.height).unwrap()+
            std::mem::size_of::<DiffusionScatteredFields>() as u64);
        c.params.output_route="direct".into();c.params.film_stock="fujifilm_provia_100f".into();
        let direct=super::super::planned_gpu_field_bytes(&c).unwrap();assert!(direct<fields);
        c.params.diffusion_strength=0.;
        assert_eq!(super::super::planned_gpu_field_bytes(&c).unwrap(),std::mem::size_of::<DiffusionScatteredFields>());
    }
    #[test]
    fn gpu_cap_and_forged_execution_plan_cannot_borrow_unreserved_bytes() {
        let mut c=config(1536,1024);c.memory_budget_bytes=384*MIB;
        let plan=DetailContext::preflight(&c).unwrap();
        assert!(plan.peak_reserved_bytes<=c.memory_budget_bytes);
        assert!(execution_budget(&c,&plan).is_some());
        let mut bad=plan.clone();bad.gpu_execution_budget_bytes+=MIB;
        bad.peak_reserved_bytes=super::super::gpu_output_bytes(&c)+bad.stage_cache_bytes+bad.spectrum_cache_bytes+bad.gpu_execution_budget_bytes-1;
        assert!(execution_budget(&c,&bad).is_none());
        let mut bad=plan.clone();bad.gpu_attempt=false;
        assert!(execution_budget(&c,&bad).is_none());
        c.gpu_attempt=false;assert!(execution_budget(&c,&plan).is_none());
    }
    #[test]
    fn missing_shared_ae_fails_before_gpu_initialization() {
        let r=root();let (path,_)=source(&r.0,16,12);let mut c=config(16,12);c.params.preview_metering=None;
        let ctx=DetailContext::build(c,&data_dir(),&path,&r.0,&CancellationToken::new()).unwrap();
        assert_eq!(ctx.backend_info().actual_backend,"cpu");
        assert_eq!(ctx.backend_info().reason,"shared_preview_metering_required");
        assert!(ctx.backend_info().cpu_fallback);drop(ctx);
        assert_eq!(fs::read_dir(&r.0).unwrap().count(),1);
    }
    /// Explicit opt-in, strict real execution: no adapter is a failure, not a pass/skip.
    #[test]
    #[ignore = "requires serialized real Vulkan execution window"]
    fn real_gpu_detail_global_grid_roi_seams_cache_cancel_and_failure() {
        let r=root();let (w,h)=(383,271);let(path,input)=source(&r.0,w,h);
        let original=fs::read(&path).unwrap();let token=CancellationToken::new();
        for variant in 0..3 {
            let mut c=config(w,h);
            if variant>=1 {c.params.diffusion_filter="black_pro_mist".into();c.params.print_diffusion_filter="black_pro_mist".into();c.params.highlight_boost_ev=1.;}
            if variant==2 {c.params.film_stock="fujifilm_provia_100f".into();c.params.output_route="direct".into();}
            let ctx=DetailContext::build(c.clone(),&data_dir(),&path,&r.0,&token).unwrap();
            assert_eq!(ctx.backend_info().actual_backend,"wgpu","variant {variant}: {:?}",ctx.backend_info());
            assert!(!ctx.backend_info().cpu_fallback);assert!(ctx.backend_info().gpu_batches>0);
            assert_eq!(ctx.identity().algorithm,ALGORITHM);assert_eq!(ctx.backend_info().quality(),"ApproximateSameWorkingGrid");
            assert_eq!(ctx.metered_ev(),Some(1.25));
            assert_eq!(ctx.pipe.params.camera.exposure_compensation_ev,0.75);
            assert_eq!(ctx.pixel_pitch_um(),35_000./w as f32);
            let gpu=ctx.gpu.as_ref().unwrap();
            let before=gpu.backend.thread_submits();
            let full=ctx.pipe.process_gpu_resident_tile_f32_controlled(&input,w,h,
                TileContext{full_width:w,full_height:h,x:0,y:0},gpu.backend,Some(&gpu.fields),||true).expect("whole-grid GPU oracle");
            assert!(gpu.backend.thread_submits()>before);
            let reference:Vec<f32>=full.data.chunks_exact(3).flat_map(|p|
                spektrafilm_core::output_color::to_linear_srgb([p[0] as f64,p[1] as f64,p[2] as f64],&ctx.pipe.params.io.output_color_space)
                    .map(|v|(v*2f64.powf(c.params.brightness_ev)) as f32)).collect();
            drop(full);
            let whole=ctx.render_region(Rect{x:0,y:0,w:w as usize,h:h as usize},&token).unwrap();
            let mut max=0f32;let mut sum=0f64;
            for(a,b)in whole.rgb.iter().zip(&reference){let e=(a-b).abs();max=max.max(e);sum+=(e as f64).powi(2);}
            // This threshold is solely GPU tile/global consistency, not CPU
            // perceptual equivalence. Report the error even when it passes.
            let rms=(sum/whole.rgb.len() as f64).sqrt();
            eprintln!("DETAIL_GPU_GRID variant={variant} max={max} rms={rms} submits={} pitch={} ae={:?}",ctx.backend_info().gpu_batches,ctx.pixel_pitch_um(),ctx.metered_ev());
            assert!(max<2e-4,"GPU ROI/global mismatch: {max}");
            for rect in [Rect{x:245,y:247,w:35,h:24},Rect{x:251,y:0,w:132,h:19},Rect{x:0,y:257,w:23,h:14},Rect{x:381,y:269,w:2,h:2}] {
                let roi=ctx.render_region(rect,&token).unwrap();let s=roi.sample_rect;
                for y in 0..s.h {let begin=((s.y+y)*w as usize+s.x)*3;
                    assert_eq!(&roi.rgb[y*s.w*3..(y+1)*s.w*3],&whole.rgb[begin..begin+s.w*3]);}
            }
            // Warm cache must retain the actual GPU identity without new submits.
            let rect=Rect{x:381,y:269,w:2,h:2};let a=ctx.render_region(rect,&token).unwrap();
            let count=ctx.backend_info().gpu_batches;let b=ctx.render_region(rect,&token).unwrap();
            assert_eq!(a.rgb,b.rgb);assert_eq!(count,ctx.backend_info().gpu_batches);
            assert!(ctx.cache_bytes().unwrap()<=c.stage_cache_bytes);
            ctx.clear_cache().unwrap();assert_eq!(ctx.cache_bytes().unwrap(),0);
            assert_eq!(a.rgb,ctx.render_region(rect,&token).unwrap().rgb);
            assert!(ctx.backend_info().gpu_batches>count);
            let cancelled=CancellationToken::new();cancelled.cancel();
            assert!(matches!(ctx.render_region(rect,&cancelled),Err(DetailError::Cancelled)));
            assert_eq!(a.rgb,ctx.render_region(rect,&token).unwrap().rgb);
            // A terminal failure after publication cannot return CPU pixels,
            // even when a matching cached tile is already present.
            gpu.failed.store(true,Ordering::Release);
            assert!(matches!(ctx.render_region(rect,&token),Err(DetailError::GpuExecutionFailed)));
            assert_eq!(ctx.identity().algorithm,ALGORITHM);
            drop(ctx);assert_eq!(fs::read_dir(&r.0).unwrap().count(),1);
        }
        assert_eq!(fs::read(&path).unwrap(),original);
    }
}
