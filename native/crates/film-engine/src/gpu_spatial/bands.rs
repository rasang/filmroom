//! Streaming physical PSF. Each RGB row is read once and written once if
//! the source lookahead fits. A very wide quarter-scale lobe may instead
//! use a second sequential read of the source, never a staged scalar plane.
//! Every horizontal and vertical output sample is computed exactly once.
//! All indexing, box cells and interpolation are anchored to the full image.

use super::{Axis, File, OpenOptions, OwnedOutput, Path, PhysicalBlurPlan, PhysicalMetrics,
    Read, Seek, SeekFrom, Write, cancelled, invalid, io, sample_axis};
use spektrafilm_gpu::HalationComponentGpu;
use spektrafilm_gpu::wgpu_backend::{PhysicalBlurStrip, WgpuBackend};

const MIB: u64 = 1 << 20;
const MAX_DISPATCH: u64 = 1024 * 1024;
const FACTORS: [u32; 3] = [1, 2, 4];

// A pair carries only the H rows that a later dispatch will consume. Earlier
// rows in the overlap have already been retained in History. Return no tail
// at the physical bottom, including the clipped last cell of a small grid.
#[derive(Clone, Copy)]
struct Pair {
    lo: u32,
    hi: u32,
    fresh: u32,
    keep: u32,
}

impl Pair {
    fn window(p: PhysicalBlurPlan, start: u32, end: u32) -> Self {
        let lo = start.saturating_sub(p.radius);
        let hi = (end + p.radius).min(p.height);
        let fresh = if start == 0 { 0 } else { (start + p.radius).min(p.height) };
        let keep = if end == p.height { hi } else { fresh.max(end.saturating_sub(p.radius)) };
        Self { lo, hi, fresh, keep }
    }
}

#[derive(Clone, Copy, Default)]
struct Cost {
    calls: u32,
    submits: u32,
    // Logical f32 samples crossing the host/device boundary, both directions.
    samples: u64,
}


#[derive(Clone, Copy)]
pub(crate) struct Dispatch {
    pub component: u32,
    pub channel: u32,
    pub sigma: f32,
    pub axis: Axis,
    pub width: u32,
    pub height: u32,
    pub start: u32,
    pub kept: u32,
    pub radius: u32,
    // Paired vertical jobs carry a filtered input prefix and return a
    // filtered suffix alongside the vertical output (both in rows).
    pub pair: Option<[u32;2]>,
}

#[derive(Clone, Copy)]
struct Term {
    grid: PhysicalBlurPlan,
    component: u32,
    channel: u32,
    weight: f32,
}

// [v0, v1) are the new vertical output rows. Keep the previous final
// two rows for the interpolation across a band boundary. The horizontal
// strip [top, bottom) can directly serve the vertical convolution.
#[derive(Clone, Copy)]
struct Coverage {
    v0: u32,
    v1: u32,
    top: u32,
    bottom: u32,
    filled: u32,
    rows_per_call: u32,
    cols_per_call: u32,
    paired: Option<u32>,
    cost: Cost,
}

pub(crate) const PHYSICAL_AXIS_TAP_LIMIT: u32 = 256_000_000;

impl Term {
    fn coverage(self, y: u32, end: u32, pixels: u64) -> Option<Coverage> {
        let p = self.grid;
        let edge = |n: u32| {
            if n == 0 { 0 }
            else { (n.div_ceil(p.factor) + u32::from(p.factor > 1)).min(p.height) }
        };
        let (v0, v1) = (edge(y), edge(end));
        let top = v0.saturating_sub(p.radius);
        let bottom = (v1 + p.radius).min(p.height);
        let filled = if y == 0 { 0 } else { (v0 + p.radius).min(p.height) };
        let taps = PHYSICAL_AXIS_TAP_LIMIT / (2 * p.radius + 1);
        let rows_per_call = (pixels as u32).min(taps) / p.width;
        let cols_per_call = (pixels as u32 / (bottom - top).max(1)).min(taps / (v1-v0).max(1));
        if rows_per_call == 0 || cols_per_call == 0 { return None; }
        let count = (bottom-filled).div_ceil(rows_per_call)
            + if v0<v1 {p.width.div_ceil(cols_per_call)} else {0};
        let mut cost = Cost {
            calls: count, submits: count,
            samples: if v0<v1 {
                u64::from(2*(bottom-filled)+(bottom-top)+(v1-v0))*u64::from(p.width)
            } else { 0 },
        };
        // Keep H on the device for up to eight normal cancellation intervals.
        // Chunk boundaries are aligned for the optional four-column FIR.
        let fence = taps & !3;
        let head = if v0 == 0 {p.radius} else {0};
        let rows = (pixels as u32 / p.width).saturating_sub(2*p.radius)
            .min((8*fence / p.width).saturating_sub(head) / 2);
        let mut paired = None;
        if v0<v1 && rows!=0 && (v1-v0).div_ceil(rows) < count {
            let mut candidate = Cost::default();
            for start in (v0..v1).step_by(rows as usize) {
                let end = (start+rows).min(v1);
                let Pair {lo,hi,fresh,keep} = Pair::window(p,start,end);
                let work = (hi-fresh+end-start)*p.width;
                candidate.submits += work.div_ceil(fence);
                candidate.calls += 1;
                candidate.samples += u64::from(hi-lo+hi-keep+end-start)*u64::from(p.width);
            }
            // When the halo nearly fills the input, adjacent pairs may
            // exchange more than two ordinary strips. Avoid that inversion.
            if candidate.submits <= cost.submits && candidate.samples <= cost.samples {
                paired = Some(rows);
                cost = candidate;
            }
        }
        Some(Coverage { v0, v1, top, bottom, filled, rows_per_call, cols_per_call, paired, cost })
    }
}

const OUT_CHUNK_ROWS: usize = 32;
// At most one more term can be live. Cap unusually wide panoramas,
// and never borrow from the GPU, checkpoint or output reservations.
const MAX_OVERLAP_BYTES: u64 = 16 * 1024 * 1024;

pub(crate) struct Bands {
    width: u32,
    height: u32,
    rows: u32,
    // Working rows ahead of the current payload on each absolute grid.
    ahead: [u32;3],
    far: bool,
    terms: Vec<Term>,
    pixels: u64,
    out_chunk_rows: usize,
    double_buf_output: bool,
    overlap_cap: usize,
    pub calls: u32,
    pub peak_bytes: u64,
}

impl Bands {
    pub(crate) fn plan(width: u32, height: u32, components: &[HalationComponentGpu;4],
        max_pixels: u64, multiscale: bool) -> Option<Self> {
        // Retain disk-backed execution for reference mode, the resource
        // census and small plans without a useful streaming window.
        if !multiscale || cfg!(feature="resource-audit") || cfg!(target_endian="big")
            || width == 0 || height == 0 || width > 40000 || height > 40000
            || max_pixels < 64 * 1024 { return None; }
        let mut ahead = [0;3];
        let mut terms = Vec::with_capacity(12);
        for (k, component) in components.iter().enumerate() {
            for c in 0..3 {
                let grid = PhysicalBlurPlan::new(width, height, component.sigma_px[c], true)?;
                // A reduced kernel must have the exact support used by the shader.
                if grid.radius > 16383 || !component.weight[c].is_finite()
                    || spektrafilm_gpu::back_reflection_fir_radius(grid.sigma.max(0.01))? != grid.radius {
                    return None;
                }
                let i = FACTORS.iter().position(|&d| d == grid.factor)?;
                ahead[i] = ahead[i].max(grid.radius + u32::from(grid.factor > 1));
                terms.push(Term { grid, component:k as u32, channel:c as u32,
                    weight:component.weight[c] });
            }
        }
        let mut plan = Self { width, height, terms, ahead, far:false, rows:0,
            pixels:max_pixels.min(MAX_DISPATCH), out_chunk_rows:1, double_buf_output:false,
            overlap_cap:0, calls:0, peak_bytes:0 };
        let budget = max_pixels.checked_mul(crate::adreno::BAND_BYTES_PER_PIXEL)?;
        let mut best = None;
        for far in [false, true] {
            if far && (ahead[2] == 0 || 4 * ahead[2] <= ahead[0].max(2 * ahead[1])) { continue; }
            plan.far = far;
            for rows in (64..=768).rev().step_by(16) {
                plan.rows = rows;
                let peak = plan.peak();
                if peak > budget { continue; }
                if let Some(cost) = plan.cost() {
                    // A full map costs more than a four-byte completion fence.
                    // Charge the extra source scan explicitly and use bytes
                    // to break ties between equally batched windows.
                    let extra = if far { u64::from(cost.submits) } else { 0 };
                    let score = (u64::from(cost.submits)+u64::from(cost.calls)+extra, cost.samples);
                    if best.is_none_or(|(prev,_,_,_,_)| score < prev) {
                        best = Some((score, rows, far, cost.calls, peak));
                    }
                }
            }
        }
        let (_,rows,far,calls,peak_bytes) = best?;
        let term_slot = u64::from(width) * u64::from(rows.min(height) + 2) * 4;
        let row_bytes = u64::from(width) * 12;
        // output_rows is allocated only after all term/pending buffers are dropped,
        // so one or two chunk buffers reuse the budgeted term_slot at 0 extra RAM.
        let double_buf_output = row_bytes > 0 && term_slot >= row_bytes * 2;
        let out_chunk_rows = if double_buf_output {
            (term_slot / (row_bytes * 2)).clamp(1, OUT_CHUNK_ROWS as u64) as usize
        } else if row_bytes > 0 {
            (term_slot / row_bytes).clamp(1, OUT_CHUNK_ROWS as u64) as usize
        } else { 1 };
        let overlap_cap = budget.saturating_sub(peak_bytes).min(term_slot).min(MAX_OVERLAP_BYTES) as usize;
        Some(Self {
            rows,
            far,
            out_chunk_rows,
            double_buf_output,
            overlap_cap,
            calls,
            peak_bytes: peak_bytes + overlap_cap as u64,
            ..plan
        })
    }

    fn raw_ahead(&self) -> u32 {
        let near = self.ahead[0].max(self.ahead[1] * 2);
        if self.far { near } else { near.max(self.ahead[2] * 4) }
    }

    fn cost(&self) -> Option<Cost> {
        let mut total = Cost::default();
        for start in (0..self.height).step_by(self.rows as usize) {
            let end = (start+self.rows).min(self.height);
            for term in &self.terms {
                let cost = term.coverage(start, end, self.pixels)?.cost;
                total.calls = total.calls.checked_add(cost.calls)?;
                total.submits = total.submits.checked_add(cost.submits)?;
                total.samples = total.samples.checked_add(cost.samples)?;
            }
        }
        Some(total)
    }

    fn grid_rows(&self, i: usize) -> u32 {
        let d = FACTORS[i];
        let extra = if i == 0 { self.raw_ahead() } else { self.ahead[i] };
        (self.rows/d + extra).min(self.height.div_ceil(d))
    }

    fn peak(&self) -> u64 {
        let w = u64::from(self.width);
        // 48 B/device sample + borrowed axis strip and returned f32
        // samples. Add kernel, immutable constants, uniforms and metadata.
        let mut peak = self.pixels * 64 + 4 * MIB;
        let rows = u64::from(self.rows.min(self.height));
        peak += w * 12 * (rows + 4); // signed sums and a far-source box
        peak += w * 2 * (std::mem::size_of::<Column>() as u64 + 4); // indices + two lines
        for (i, &d) in FACTORS.iter().enumerate() {
            if i == 0 || self.ahead[i] != 0 {
                peak += u64::from(self.grid_rows(i)) * u64::from(self.width.div_ceil(d)) * 12;
            }
        }
        for term in &self.terms {
            let p = term.grid;
            // Horizontal history plus the two bilinear carry rows per term.
            peak += u64::from(p.width) * u64::from((self.rows/p.factor + 2*p.radius + 1).min(p.height) + 2) * 4;
        }
        // Single-term vertical output slot (also reused exclusively by output_rows after terms finish).
        peak + w * (rows + 2) * 4
    }
}

// Inline Cody-Waite degree-7 log10 approximation for normal positive finite f32
// (caller clamps >= 1e-10 and verifies finiteness). Max abs error vs f64::log10
// across [1e-10, 1e7] is <= 5.1e-7 (< 2e-6 EV), avoiding 151M libm logf calls.
#[inline(always)]
pub(crate) fn fast_log10_f32(x: f32) -> f32 {
    let bits = x.to_bits();
    let adj = bits.wrapping_sub(0x3f35_04f3);
    let e = (adj as i32 >> 23) as f32;
    let m = f32::from_bits((adj & 0x007f_ffff).wrapping_add(0x3f35_04f3));
    let z = (m - 1.0) / (m + 1.0);
    let z2 = z * z;
    // Split log10(2) so e * LOG10_2_HI is exact in f32 for |e| <= 128.
    const LOG10_2_HI: f32 = 0.301025390625;
    const LOG10_2_LO: f32 = 4.605038981195214e-6;
    const C1: f32 = 0.8685889638065037;
    const C3: f32 = 0.2895296546021679;
    const C5: f32 = 0.17371779276130073;
    const C7: f32 = 0.12408413768664338;
    let poly = C1 + z2 * (C3 + z2 * (C5 + z2 * C7));
    e * LOG10_2_HI + (e * LOG10_2_LO + z * poly)
}

#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
struct MappedBandInput {
    ptr: *const u8,
    len: usize,
    released_bytes: usize,
}
#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
unsafe impl Send for MappedBandInput {}
#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
unsafe impl Sync for MappedBandInput {}
#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
impl MappedBandInput {
    fn try_map(file: &File, bytes: u64) -> Option<Self> {
        use std::os::fd::AsRawFd;
        let meta = file.metadata().ok()?;
        if !meta.is_file() || bytes == 0 || bytes > isize::MAX as u64 || meta.len() != bytes {
            return None;
        }
        let len = usize::try_from(bytes).ok()?;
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
        unsafe {
            let _ = libc::madvise(ptr, len, libc::MADV_SEQUENTIAL);
        }
        Some(Self { ptr: ptr as *const u8, len, released_bytes: 0 })
    }

    fn as_slice(&self) -> &[u8] {
        unsafe { std::slice::from_raw_parts(self.ptr, self.len) }
    }

    fn release_before(&mut self, byte_offset: u64) {
        let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
        let page = if page > 0 { page as usize } else { 4096 };
        let end = usize::try_from(byte_offset).unwrap_or(self.len).min(self.len) & !(page - 1);
        if end > self.released_bytes {
            unsafe {
                let _ = libc::madvise(
                    self.ptr.add(self.released_bytes) as *mut libc::c_void,
                    end - self.released_bytes,
                    libc::MADV_DONTNEED,
                );
            }
            self.released_bytes = end;
        }
    }
}
#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
impl Drop for MappedBandInput {
    fn drop(&mut self) {
        if !self.ptr.is_null() && self.len > 0 {
            unsafe {
                let _ = libc::madvise(self.ptr as *mut libc::c_void, self.len, libc::MADV_DONTNEED);
                let _ = libc::munmap(self.ptr as *mut libc::c_void, self.len);
            }
        }
    }
}

// Interleaved full-width RGB rows. Wrap only between complete rows.
// The current payload remains live until all signed sums have been applied.
struct Input {
    data: Vec<f32>,
    width: u32,
    rows: u32,
    loaded: u32,
}

fn zeros(len: usize) -> io::Result<Vec<f32>> {
    let mut v = Vec::new();
    v.try_reserve_exact(len).map_err(|_| io::Error::other("Unavailable physical workspace"))?;
    v.resize(len, 0.);
    Ok(v)
}

fn read_rows(src: &mut File, mapped: Option<&[u8]>, byte_offset: u64, values: &mut [f32],
             metrics: &mut PhysicalMetrics, check: &mut impl FnMut()->bool) -> io::Result<()> {
    if let Some(src_bytes) = mapped {
        use rayon::prelude::*;
        let total_bytes = values.len() * 4;
        let begin = usize::try_from(byte_offset).map_err(|_| invalid("Physical input offset overflow"))?;
        let end = begin.checked_add(total_bytes).ok_or_else(|| invalid("Physical input offset overflow"))?;
        if end > src_bytes.len() {
            return Err(invalid("Truncated physical input"));
        }
        cancelled(check)?;
        let src_slice = &src_bytes[begin..end];
        let all_finite = if values.len() >= 262_144 && rayon::current_num_threads() > 1 {
            const CHUNK_F32: usize = 262_144; // 1 MiB
            values
                .par_chunks_mut(CHUNK_F32)
                .enumerate()
                .map(|(idx, dst)| {
                    let off = idx * CHUNK_F32 * 4;
                    let n = dst.len() * 4;
                    bytemuck::cast_slice_mut::<f32, u8>(dst)
                        .copy_from_slice(&src_slice[off..off + n]);
                    spektrafilm_gpu::finite_f32(dst)
                })
                .reduce(|| true, |a, b| a & b)
        } else {
            bytemuck::cast_slice_mut::<f32, u8>(values).copy_from_slice(src_slice);
            spektrafilm_gpu::finite_f32(values)
        };
        if !all_finite {
            return Err(invalid("Nonfinite physical input"));
        }
        metrics.bytes_read += total_bytes as u64;
        return Ok(());
    }
    for chunk in values.chunks_mut(512*1024) {
        cancelled(check)?;
        src.read_exact(bytemuck::cast_slice_mut(chunk))?;
        if !spektrafilm_gpu::finite_f32(chunk) { return Err(invalid("Nonfinite physical input")); }
        metrics.bytes_read += chunk.len() as u64 * 4;
    }
    Ok(())
}

impl Input {
    fn new(width: u32, rows:u32) -> io::Result<Self> {
        Ok(Self { width, rows, loaded:0, data:zeros(width as usize * rows as usize * 3)? })
    }

    fn row(&self, y:u32) -> &[f32] {
        debug_assert!(y < self.loaded && y + self.rows >= self.loaded);
        let stride = self.width as usize * 3;
        let start = (y % self.rows) as usize * stride;
        &self.data[start..start+stride]
    }

    fn read(&mut self, src:&mut File, mapped: Option<&[u8]>, end:u32, metrics:&mut PhysicalMetrics,
            check:&mut impl FnMut()->bool) -> io::Result<()> {
        if end <= self.loaded { return Ok(()); }
        let len = u64::from(self.width)*12;
        if mapped.is_none() {
            src.seek(SeekFrom::Start(u64::from(self.loaded)*len))?;
        }
        let stride = self.width as usize * 3;
        while self.loaded < end {
            let at = self.loaded % self.rows;
            let n = (end-self.loaded).min(self.rows-at);
            let byte_offset = u64::from(self.loaded) * len;
            read_rows(src, mapped, byte_offset, &mut self.data[at as usize*stride..(at+n) as usize*stride], metrics, check)?;
            self.loaded += n;
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    fn reduce(&mut self, src:&mut File, mapped: Option<&[u8]>, raw:&Input, factor:u32, height:u32, end:u32,
              far:bool, metrics:&mut PhysicalMetrics, check:&mut impl FnMut()->bool) -> io::Result<()> {
        use rayon::prelude::*;
        if end <= self.loaded { return Ok(()); }
        let stride = raw.width as usize * 3;
        let out_stride = self.width as usize * 3;
        let factor_usize = factor as usize;
        if far {
            if mapped.is_none() {
                src.seek(SeekFrom::Start(u64::from(self.loaded*factor)*stride as u64*4))?;
            }
            let mut extra = zeros(stride * factor_usize)?;
            while self.loaded < end {
                cancelled(check)?;
                let y = self.loaded * factor;
                let n = (height-y).min(factor);
                let byte_offset = u64::from(y) * stride as u64 * 4;
                read_rows(src, mapped, byte_offset, &mut extra[..n as usize * stride], metrics, check)?;
                let start = (self.loaded % self.rows) as usize * out_stride;
                let line = &mut self.data[start..start+out_stride];
                let raw_w = raw.width;
                let extra_slice = &extra[..n as usize * stride];
                let reduce_pixel = |(x, pixel): (usize, &mut [f32])| {
                    let x0 = x * factor_usize;
                    let cols = (raw_w - x as u32 * factor).min(factor);
                    let mut sum = [0.0f32; 3];
                    for offset in 0..n as usize {
                        let row_base = offset * stride + x0 * 3;
                        let block = &extra_slice[row_base..row_base + cols as usize * 3];
                        for rgb in block.chunks_exact(3) {
                            sum[0] += rgb[0];
                            sum[1] += rgb[1];
                            sum[2] += rgb[2];
                        }
                    }
                    let k = 1.0 / (n * cols) as f32;
                    pixel[0] = sum[0] * k;
                    pixel[1] = sum[1] * k;
                    pixel[2] = sum[2] * k;
                };
                if self.width >= 512 {
                    line.par_chunks_exact_mut(3).enumerate().for_each(reduce_pixel);
                } else {
                    line.chunks_exact_mut(3).enumerate().for_each(reduce_pixel);
                }
                self.loaded += 1;
            }
            return Ok(());
        }
        let raw_w = raw.width;
        while self.loaded < end {
            cancelled(check)?;
            let at = self.loaded % self.rows;
            let batch = (end - self.loaded).min(self.rows - at);
            let start_row = self.loaded;
            let slice = &mut self.data[at as usize * out_stride..(at + batch) as usize * out_stride];
            let reduce_row = |(di, line): (usize, &mut [f32])| {
                let row_idx = start_row + di as u32;
                let y = row_idx * factor;
                let n = (height - y).min(factor);
                line.fill(0.0);
                // Preserve the exact row-major accumulation order for each channel.
                for offset in 0..n {
                    let input = raw.row(y + offset);
                    for (pixel, block) in line.chunks_exact_mut(3).zip(input.chunks(factor_usize * 3)) {
                        for rgb in block.chunks_exact(3) {
                            pixel[0] += rgb[0];
                            pixel[1] += rgb[1];
                            pixel[2] += rgb[2];
                        }
                    }
                }
                for (x, pixel) in line.chunks_exact_mut(3).enumerate() {
                    let cols = (raw_w - x as u32 * factor).min(factor);
                    let k = 1.0 / (n * cols) as f32;
                    pixel[0] *= k;
                    pixel[1] *= k;
                    pixel[2] *= k;
                }
            };
            if batch >= 4 && self.width >= 256 {
                slice.par_chunks_exact_mut(out_stride).enumerate().for_each(reduce_row);
            } else {
                slice.chunks_exact_mut(out_stride).enumerate().for_each(reduce_row);
            }
            self.loaded += batch;
        }
        Ok(())
    }
}

/// Fused single-pass d=2 + d=4 reduction over the synchronized range where both
/// grids read the same 4-row raw strips, preserving bit-exact row-major f32 sums.
fn reduce_d2_d4_fused(
    raw: &Input,
    d2: &mut Input,
    d4: &mut Input,
    height: u32,
    until2: u32,
    until4: u32,
    check: &mut impl FnMut() -> bool,
) -> io::Result<()> {
    use rayon::prelude::*;
    let raw_w = raw.width;
    let out2_stride = d2.width as usize * 3;
    let out4_stride = d4.width as usize * 3;
    while d4.loaded < until4 && d2.loaded == d4.loaded.saturating_mul(2) && d2.loaded + 2 <= until2 {
        cancelled(check)?;
        let at4 = d4.loaded % d4.rows;
        let at2 = d2.loaded % d2.rows;
        let max4_from_until2 = (until2 - d2.loaded) / 2;
        let max4_from_d2_wrap = (d2.rows - at2) / 2;
        let batch4 = (until4 - d4.loaded)
            .min(d4.rows - at4)
            .min(max4_from_until2)
            .min(max4_from_d2_wrap);
        if batch4 == 0 {
            break;
        }
        let start4 = d4.loaded;
        let slice4 = &mut d4.data[at4 as usize * out4_stride..(at4 + batch4) as usize * out4_stride];
        let slice2 = &mut d2.data[at2 as usize * out2_stride..(at2 + batch4 * 2) as usize * out2_stride];
        let work = |(di, (line4, pair2)): (usize, (&mut [f32], &mut [f32]))| {
            let row4 = start4 + di as u32;
            let y4 = row4 * 4;
            let n4 = (height - y4).min(4);
            let (line2_a, line2_b) = pair2.split_at_mut(out2_stride);
            line4.fill(0.0);
            line2_a.fill(0.0);
            let has_b = y4 + 2 < height;
            if has_b {
                line2_b.fill(0.0);
            }
            for offset in 0..n4 {
                let input = raw.row(y4 + offset);
                // Bit-exact d=4 accumulation over raw row
                for (pixel, block) in line4.chunks_exact_mut(3).zip(input.chunks(4 * 3)) {
                    for rgb in block.chunks_exact(3) {
                        pixel[0] += rgb[0];
                        pixel[1] += rgb[1];
                        pixel[2] += rgb[2];
                    }
                }
                // Bit-exact d=2 accumulation over the same hot raw row
                let dst2 = if offset < 2 { &mut *line2_a } else { &mut *line2_b };
                for (pixel, block) in dst2.chunks_exact_mut(3).zip(input.chunks(2 * 3)) {
                    for rgb in block.chunks_exact(3) {
                        pixel[0] += rgb[0];
                        pixel[1] += rgb[1];
                        pixel[2] += rgb[2];
                    }
                }
            }
            for (x, pixel) in line4.chunks_exact_mut(3).enumerate() {
                let cols = (raw_w - x as u32 * 4).min(4);
                let k = 1.0 / (n4 * cols) as f32;
                pixel[0] *= k;
                pixel[1] *= k;
                pixel[2] *= k;
            }
            let n2_a = (height - y4).min(2);
            for (x, pixel) in line2_a.chunks_exact_mut(3).enumerate() {
                let cols = (raw_w - x as u32 * 2).min(2);
                let k = 1.0 / (n2_a * cols) as f32;
                pixel[0] *= k;
                pixel[1] *= k;
                pixel[2] *= k;
            }
            if has_b {
                let n2_b = (height - (y4 + 2)).min(2);
                for (x, pixel) in line2_b.chunks_exact_mut(3).enumerate() {
                    let cols = (raw_w - x as u32 * 2).min(2);
                    let k = 1.0 / (n2_b * cols) as f32;
                    pixel[0] *= k;
                    pixel[1] *= k;
                    pixel[2] *= k;
                }
            }
        };
        if batch4 >= 4 && d4.width >= 256 {
            slice4
                .par_chunks_exact_mut(out4_stride)
                .zip(slice2.par_chunks_exact_mut(out2_stride * 2))
                .enumerate()
                .for_each(work);
        } else {
            slice4
                .chunks_exact_mut(out4_stride)
                .zip(slice2.chunks_exact_mut(out2_stride * 2))
                .enumerate()
                .for_each(work);
        }
        d4.loaded += batch4;
        d2.loaded += batch4 * 2;
    }
    Ok(())
}

struct History {
    horizontal: Vec<f32>,
    carry: Vec<f32>,
    top: u32,
}

impl History {
    fn new(term:Term, rows:u32) -> io::Result<Self> {
        let p = term.grid;
        let n = (rows / p.factor + 2*p.radius + 1).min(p.height);
        Ok(Self { horizontal:zeros(n as usize * p.width as usize)?,
            carry:zeros(2 * p.width as usize)?, top:0 })
    }

    fn slide(&mut self, top: u32, filled: u32, width: usize) {
        let skip = (top - self.top) as usize * width;
        self.horizontal.copy_within(skip..skip + (filled - top) as usize * width, 0);
        self.top = top;
    }

    fn fill_channel(plane: &mut [f32], grid: &Input, first: u32, w: usize, channel: usize) {
        let fill = |(dy, dst): (usize, &mut [f32])| {
            let src = grid.row(first + dy as u32);
            for (v, rgb) in dst.iter_mut().zip(src.chunks_exact(3)) { *v = rgb[channel]; }
        };
        if plane.len() >= 8 * w && w >= 512 {
            use rayon::prelude::*;
            plane.par_chunks_exact_mut(w).enumerate().for_each(fill);
        } else {
            plane.chunks_exact_mut(w).enumerate().for_each(fill);
        }
    }

    /// Fuse only complete, independent horizontal/vertical pairs. Decide
    /// admission against the existing history slices before mutating them.
    /// A rejected pair uses the same single-axis or split-strip fallback.
    fn reduced_batch(
        gpu: &WgpuBackend, terms: &[Term], states: &mut [Self], grids: &[Input],
        y: u32, end: u32, pixels: u64, check: &mut impl FnMut() -> bool,
    ) -> io::Result<std::collections::VecDeque<Vec<f32>>> {
        let budget = pixels * 64;
        let mut accepted = Vec::with_capacity(terms.len());
        let mut probes = Vec::with_capacity(terms.len());
        for (&term, state) in terms.iter().zip(states.iter()) {
            let p = term.grid;
            if p.factor < 2 { break; }
            let c = term.coverage(y, end, pixels).ok_or_else(|| invalid("Invalid strip coverage"))?;
            if c.paired.is_none_or(|n| c.v1 - c.v0 > n) { break; }
            let pair = Pair::window(p, c.v0, c.v1);
            let len = (pair.hi - pair.lo) as usize * p.width as usize;
            if pair.lo != c.top || pair.hi != c.bottom || len > state.horizontal.len() { break; }
            probes.push(PhysicalBlurStrip {
                data: &state.horizontal[..len], width: p.width, height: pair.hi - pair.lo, sigma: p.sigma,
                window: [c.v0 - pair.lo, c.v1 - c.v0], history: [pair.fresh - pair.lo, pair.hi - pair.keep],
            });
            if !gpu.physical_strips_fit(&probes, budget) { break; }
            accepted.push((term, c, pair, len));
        }
        if accepted.len() < 2 { return Ok(Default::default()); }
        drop(probes);
        let mut strips = Vec::with_capacity(accepted.len());
        for ((term, c, pair, len), state) in accepted.into_iter().zip(states) {
            cancelled(check)?;
            let p = term.grid;
            let w = p.width as usize;
            state.slide(c.top, c.filled, w);
            let data = &mut state.horizontal[..len];
            let grid = &grids[p.factor.trailing_zeros() as usize];
            Self::fill_channel(&mut data[(pair.fresh-pair.lo) as usize*w..], grid, pair.fresh, w, term.channel as usize);
            strips.push(PhysicalBlurStrip {
                data, width: p.width, height: pair.hi - pair.lo, sigma: p.sigma,
                window: [c.v0 - pair.lo, c.v1 - c.v0], history: [pair.fresh - pair.lo, pair.hi - pair.keep],
            });
        }
        let result = gpu.export_physical_blur_strips(&strips, budget, &mut || !check());
        cancelled(check)?;
        let results = result.filter(|v| v.len() == strips.len())
            .ok_or_else(|| io::Error::other("Physical GPU batch failed"))?;
        Ok(results.into())
    }

    #[allow(clippy::too_many_arguments)]
    fn evaluate(&mut self, term:Term, grid:&Input, y:u32, cover:Coverage,
                mut batched: Option<Vec<f32>>, mut term_rows: Vec<f32>, max_reuse_bytes: u64,
                check:&mut impl FnMut()->bool, metrics:&mut PhysicalMetrics,
                blur:&mut impl FnMut(&[f32], Dispatch, Option<Vec<f32>>)->io::Result<Vec<f32>>) -> io::Result<Vec<f32>> {
        let p = term.grid;
        let w = p.width as usize;
        let c = term.channel as usize;
        let Coverage {v0,v1,top,bottom,filled,rows_per_call,cols_per_call,paired,..} = cover;
        let pos = |row:u32| (row-top) as usize * w;
        // Slide the overlap rather than regenerating it on the next band.
        if batched.is_none() { self.slide(top, filled, w); }
        let template = Dispatch { component:term.component, channel:term.channel, sigma:p.sigma,
            axis:Axis::Horizontal, width:p.width, height:0, start:0, kept:p.width, radius:p.radius, pair:None };
        let mut submit = |v:&[f32], job:Dispatch, check: &mut dyn FnMut()->bool, ready: Option<Vec<f32>>| -> io::Result<Vec<f32>> {
            let count = job.kept as usize * if job.axis==Axis::Horizontal {
                job.height as usize
            } else { job.width as usize };
            let count=count + job.pair.map_or(0,|[_,tail]| tail as usize*w);
            let values = blur(v,job,ready)?;
            // A callback can complete while the request is cancelled. Retire
            // it without publishing or interpreting the interrupted payload.
            cancelled(&mut ||check())?;
            if values.len() != count || !spektrafilm_gpu::finite_f32(&values) {
                return Err(invalid("Invalid physical callback output"));
            }
            metrics.expanded_pixels += v.len() as u64;
            metrics.directional_tiles += 1;
            Ok(values)
        };
        let first = if p.factor == 1 {y} else {(y/p.factor).saturating_sub(1)};
        let saved = (v0-first) as usize * w;
        let needed = (v1-first) as usize * w;
        if term_rows.capacity() >= needed && (term_rows.capacity() as u64) * 4 <= max_reuse_bytes {
            term_rows.resize(needed, 0.);
        } else {
            drop(term_rows);
            term_rows = zeros(needed)?;
        }
        term_rows[..saved].copy_from_slice(&self.carry[2*w-saved..]);
        if let Some(rows)=paired {
            // Forward only the live H suffix to the next pair (or ordinary
            // strip). It comes back in the same map as the compact V output.
            for start in (v0..v1).step_by(rows as usize) {
                cancelled(check)?;
                let end = (start+rows).min(v1);
                let Pair {lo,hi,fresh,keep} = Pair::window(p,start,end);
                // Rows that have not seen H are scratch until the callback
                // returns. Write directly behind the retained overlap.
                let plane = &mut self.horizontal[pos(lo)..pos(hi)];
                let prefix = pos(fresh)-pos(lo);
                if batched.is_none() {
                    Self::fill_channel(&mut plane[prefix..], grid, fresh, w, c);
                }
                let values=submit(plane, Dispatch {axis:Axis::Vertical,height:hi-lo,
                    start:start-lo, kept:end-start, pair:Some([fresh-lo,hi-keep]), ..template},check,batched.take())?;
                let (vertical,tail)=values.split_at(pos(end)-pos(start));
                term_rows[(start-first) as usize*w..(end-first) as usize*w].copy_from_slice(vertical);
                self.horizontal[pos(keep)..pos(hi)].copy_from_slice(tail);
            }
        } else {
            for start in (filled..bottom).step_by(rows_per_call as usize) {
                cancelled(check)?;
                let n = rows_per_call.min(bottom-start);
                let plane = &mut self.horizontal[pos(start)..pos(start+n)];
                if n >= 8 && w >= 512 {
                    use rayon::prelude::*;
                    plane.par_chunks_exact_mut(w).enumerate().for_each(|(di, dst)| {
                        let row = start + di as u32;
                        for (v, rgb) in dst.iter_mut().zip(grid.row(row).chunks_exact(3)) { *v = rgb[c]; }
                    });
                } else {
                    for (dst,row) in plane.chunks_exact_mut(w).zip(start..start+n) {
                        for (v, rgb) in dst.iter_mut().zip(grid.row(row).chunks_exact(3)) { *v = rgb[c]; }
                    }
                }
                let values = submit(plane,Dispatch { height:n,..template },check,None)?;
                plane.copy_from_slice(&values);
            }
            if v1 > v0 {
                for col in (0..p.width).step_by(cols_per_call as usize) {
                    cancelled(check)?;
                    let n = cols_per_call.min(p.width-col) as usize;
                    let mut cropped = Vec::new();
                    let plane = if n == w {
                        &self.horizontal[..pos(bottom)]
                    } else {
                        cropped.try_reserve_exact((bottom-top) as usize*n)
                            .map_err(|_|io::Error::other("Unavailable physical strip"))?;
                        for line in self.horizontal[..pos(bottom)].chunks_exact(w) {
                            cropped.extend_from_slice(&line[col as usize..col as usize+n]);
                        }
                        &cropped[..]
                    };
                    let values = submit(plane, Dispatch { axis:Axis::Vertical, width:n as u32,
                        height:bottom-top, start:v0-top, kept:v1-v0,..template },check,None)?;
                    for (dst,src) in term_rows[saved..].chunks_exact_mut(w).zip(values.chunks_exact(n)) {
                        dst[col as usize..col as usize+n].copy_from_slice(src);
                    }
                }
            }
        }
        let copy = term_rows.len().min(2*w);
        self.carry[2*w-copy..].copy_from_slice(&term_rows[term_rows.len()-copy..]);
        Ok(term_rows)
    }
}

// A reduced row has at most 20,000 samples. Pack both indices together
// to keep the per-column bilinear table small, without quantizing weights.
#[derive(Clone, Copy)]
struct Column(u16, u16, f32);

fn accumulate(term:Term, filtered:&[f32], y:u32, width:u32, sums:&mut [f32],
    columns:&[Column], check:&mut impl FnMut()->bool) -> io::Result<()> {
    use rayon::prelude::*;
    cancelled(check)?;
    let p = term.grid;
    let stride = width as usize;
    let n_rows = sums.len() / stride;
    let w_term = term.weight;
    if p.factor == 1 {
        if n_rows >= 8 && stride >= 512 {
            sums.par_chunks_exact_mut(stride)
                .zip(filtered.par_chunks_exact(stride))
                .for_each(|(row, source)| {
                    for (sum, &v) in row.iter_mut().zip(source) {
                        *sum += w_term * v;
                    }
                });
            cancelled(check)?;
        } else {
            for (row, source) in sums.chunks_exact_mut(stride).zip(filtered.chunks_exact(stride)) {
                cancelled(check)?;
                for (sum, &v) in row.iter_mut().zip(source) {
                    *sum += w_term * v;
                }
            }
        }
        return Ok(());
    }
    let first = (y / p.factor).saturating_sub(1) as usize;
    let pw = p.width as usize;
    if n_rows >= 8 && stride >= 512 {
        // Process row strips of 16 rows in parallel; each worker thread reuses
        // two interpolated horizontal lines identically to the serial path.
        const STRIP: usize = 16;
        sums.par_chunks_mut(stride * STRIP).enumerate().for_each_init(
            || (vec![0.0f32; stride], vec![0.0f32; stride]),
            |(upper, lower), (strip_idx, chunk)| {
                let mut top = usize::MAX;
                let mut bottom = usize::MAX;
                let fill = |idx: usize, dest: &mut [f32]| {
                    let start = (idx - first) * pw;
                    let line = &filtered[start..start + pw];
                    for (v, &Column(a, b, t)) in dest.iter_mut().zip(columns) {
                        *v = line[a as usize] * (1. - t) + line[b as usize] * t;
                    }
                };
                let base_i = strip_idx * STRIP;
                for (j, row) in chunk.chunks_exact_mut(stride).enumerate() {
                    let (a, b, weight) = sample_axis(y + (base_i + j) as u32, p.height, p.factor);
                    if a != top {
                        if a == bottom {
                            std::mem::swap(upper, lower);
                            bottom = top;
                        } else {
                            fill(a, upper);
                        }
                        top = a;
                    }
                    if b != bottom {
                        fill(b, lower);
                        bottom = b;
                    }
                    for ((sum, &u), &l) in row.iter_mut().zip(upper.iter()).zip(lower.iter()) {
                        *sum += w_term * (u * (1. - weight) + l * weight);
                    }
                }
            },
        );
        cancelled(check)?;
        return Ok(());
    }
    let mut upper = zeros(width as usize)?;
    let mut lower = zeros(width as usize)?;
    let fill = |idx:usize, dest:&mut [f32]| {
        let start = (idx-first)*pw;
        let line = &filtered[start..start+pw];
        for (v, &Column(a,b,t)) in dest.iter_mut().zip(columns) {
            *v = line[a as usize]*(1.-t) + line[b as usize]*t;
        }
    };
    let mut top = usize::MAX;
    let mut bottom = usize::MAX;
    for (i,row) in sums.chunks_exact_mut(stride).enumerate() {
        cancelled(check)?;
        let (a,b,weight) = sample_axis(y+i as u32,p.height,p.factor);
        if a != top {
            if a == bottom {
                std::mem::swap(&mut upper,&mut lower);
                bottom = top;
            } else { fill(a,&mut upper); }
            top = a;
        }
        if b != bottom {
            fill(b,&mut lower);
            bottom = b;
        }
        for ((sum,&u),&l) in row.iter_mut().zip(&upper).zip(&lower) {
            *sum += w_term*(u*(1.-weight)+l*weight);
        }
    }
    Ok(())
}

impl Bands {
    pub(crate) fn render(&self, input:&Path, output:&Path, scale:[f32;3], renormalize:bool,
        check:&mut impl FnMut()->bool,
        blur:&mut impl FnMut(&[f32], Dispatch)->io::Result<Vec<f32>>) -> io::Result<PhysicalMetrics> {
        let (metrics, _) = self.render_inner(input, output, scale, renormalize, false, None, None, check, &mut |v, j, _| blur(v, j))?;
        Ok(metrics)
    }

    /// Stream physical PSF directly to logarithmic FilmLog output (log10(max(v, 1e-10))),
    /// eliminating the 600 MiB intermediate physical file and the PostHalationRaw GPU pass.
    /// Returns the flushed output File so the caller can overlap sync_all() with FromFilmLog.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn render_film_log(
        &self,
        input: &Path,
        output: &Path,
        scale: [f32; 3],
        renormalize: bool,
        proof: Option<crate::film_log_reuse::RowProof<'_>>,
        device: Option<&WgpuBackend>,
        check: &mut impl FnMut() -> bool,
        blur: &mut impl FnMut(&[f32], Dispatch, Option<Vec<f32>>) -> io::Result<Vec<f32>>,
    ) -> io::Result<(PhysicalMetrics, File)> {
        self.render_inner(input, output, scale, renormalize, true, proof, device, check, blur)
    }

    #[allow(clippy::too_many_arguments)]
    fn render_inner(
        &self,
        input: &Path,
        output: &Path,
        scale: [f32; 3],
        renormalize: bool,
        emit_log10: bool,
        mut proof: Option<crate::film_log_reuse::RowProof<'_>>,
        device: Option<&WgpuBackend>,
        check: &mut impl FnMut() -> bool,
        blur: &mut impl FnMut(&[f32], Dispatch, Option<Vec<f32>>) -> io::Result<Vec<f32>>,
    ) -> io::Result<(PhysicalMetrics, File)> {
        use rayon::prelude::*;
        let mut metrics = PhysicalMetrics::default();
        let mut src = File::open(input)?;
        let bytes = u64::from(self.width) * u64::from(self.height) * 12;
        if src.metadata()?.len()!=bytes || scale.iter().any(|v| !v.is_finite() || *v<=-1.) {
            return Err(invalid("Invalid physical input or scale"));
        }
        cancelled(check)?;
        #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
        let mut mapped_input = MappedBandInput::try_map(&src, bytes);
        #[cfg(any(target_os = "linux", target_os = "android"))]
        unsafe {
            use std::os::unix::io::AsRawFd;
            let _ = libc::posix_fadvise(src.as_raw_fd(), 0, 0, libc::POSIX_FADV_SEQUENTIAL);
        }
        let mut dst = OpenOptions::new().create_new(true).write(true).open(output)?;
        let mut owner = OwnedOutput(output.to_owned(), false);
        #[cfg(any(target_os = "linux", target_os = "android"))]
        if bytes > 0 && bytes <= libc::off_t::MAX as u64 {
            use std::os::unix::io::AsRawFd;
            // Best-effort contiguous extent preallocation to reduce F2FS/ext4 fragmentation.
            unsafe {
                let _ = libc::fallocate(dst.as_raw_fd(), 0, 0, bytes as libc::off_t);
            }
        }
        let mut grids = vec![Input::new(self.width,self.grid_rows(0))?];
        let mut columns = vec![Vec::new()];
        for (i, d) in [(1,2), (2,4)] {
            let w = self.width.div_ceil(d);
            let enabled = self.ahead[i] != 0;
            grids.push(Input::new(w, if enabled { self.grid_rows(i) } else { 0 })?);
            columns.push(if enabled { (0..self.width).map(|x| {
                let (a,b,t)=sample_axis(x,w,d);
                Column(a as u16,b as u16,t)
            }).collect() } else { Vec::new() });
        }
        let mut states = Vec::with_capacity(self.terms.len());
        for &term in &self.terms {
            cancelled(check)?;
            states.push(History::new(term,self.rows)?);
        }
        let stride = self.width as usize * 3;
        let mut sums = zeros(stride * self.rows.min(self.height) as usize)?;
        let term_slot_bytes = u64::from(self.width) * u64::from(self.rows.min(self.height) + 2) * 4;
        let overlap_budget_bytes = term_slot_bytes.saturating_add(self.overlap_cap as u64);
        let norm = scale.map(|s| 1. / (1. + s));
        let width_usize = self.width as usize;
        // Hoisted scratch buffer shared exclusively between term evaluation and
        // band output packing (strictly <= term_slot_bytes), avoiding ~20x
        // multi-MiB mmap/zero-fault churn across bands.
        let mut shared_scratch: Vec<f32> = Vec::new();
        let write_chunk = |dst: &mut File,
                           proof: &mut Option<crate::film_log_reuse::RowProof<'_>>,
                           first: u32,
                           n_chunk: usize,
                           raw_bytes: &[u8]|
         -> io::Result<u64> {
            let batch_plan = proof
                .as_ref()
                .filter(|p| p.can_batch_rows(first, n_chunk as u32, raw_bytes.len()))
                .map(|p| p.row_digest_plan());
            if let Some((pw, pcw)) = batch_plan {
                let mut write_res: io::Result<()> = Ok(());
                let mut digests = Vec::new();
                rayon::in_place_scope(|s| {
                    let digests_ref = &mut digests;
                    s.spawn(move |_| {
                        *digests_ref = crate::film_log_reuse::hash_rows_parallel(pw, pcw, raw_bytes);
                    });
                    write_res = dst.write_all(raw_bytes);
                });
                write_res?;
                if let Some(p) = proof.as_mut() {
                    p.commit_row_digests(first, n_chunk as u32, &digests);
                }
            } else {
                dst.write_all(raw_bytes)?;
                if let Some(p) = proof.as_mut() {
                    let row_bytes = stride * 4;
                    for (index, row_slice) in raw_bytes.chunks_exact(row_bytes).enumerate() {
                        p.record_row(first + index as u32, row_slice);
                    }
                }
            }
            Ok(raw_bytes.len() as u64)
        };
        // Transfer the final packed rows (including their proof) into the
        // first dispatch of the next band. This exclusively occupies the
        // otherwise idle overlap slot until that first term is complete.
        let mut previous_tail: Option<(u32, usize, usize, Vec<f32>)> = None;
        for y in (0..self.height).step_by(self.rows as usize) {
            let end = (y + self.rows).min(self.height);
            let band = &mut sums[..(end-y) as usize*stride];
            if band.len() >= 1024 * 1024 {
                band.par_chunks_mut(stride * 16).for_each(|c| c.fill(0.));
            } else {
                band.fill(0.);
            }
            #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
            let mapped_slice = mapped_input.as_ref().map(MappedBandInput::as_slice);
            #[cfg(not(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little")))]
            let mapped_slice: Option<&[u8]> = None;
            let raw_until = (end + self.raw_ahead()).min(self.height);
            grids[0].read(&mut src, mapped_slice, raw_until, &mut metrics, check)?;

            let (raw, smaller) = grids.split_at_mut(1);
            if !self.far && self.ahead[1] != 0 && self.ahead[2] != 0 {
                let until2 = (end.div_ceil(2) + self.ahead[1]).min(self.height.div_ceil(2));
                let until4 = (end.div_ceil(4) + self.ahead[2]).min(self.height.div_ceil(4));
                let (d2_slice, d4_slice) = smaller.split_at_mut(1);
                let sync4 = d4_slice[0].loaded.max(d2_slice[0].loaded.div_ceil(2));
                let sync2 = sync4.saturating_mul(2);
                if sync4 < until4 && sync2.saturating_add(2) <= until2 {
                    if d2_slice[0].loaded < sync2 {
                        d2_slice[0].reduce(&mut src, mapped_slice, &raw[0], 2, self.height, sync2, false, &mut metrics, check)?;
                    }
                    if d4_slice[0].loaded < sync4 {
                        d4_slice[0].reduce(&mut src, mapped_slice, &raw[0], 4, self.height, sync4, false, &mut metrics, check)?;
                    }
                    reduce_d2_d4_fused(&raw[0], &mut d2_slice[0], &mut d4_slice[0], self.height, until2, until4, check)?;
                }
            }
            for (i,d) in [(1,2), (2,4)] {
                if self.ahead[i] == 0 { continue; }
                let until = (end.div_ceil(d)+self.ahead[i]).min(self.height.div_ceil(d));
                smaller[i-1].reduce(&mut src, mapped_slice, &raw[0], d, self.height, until,
                    self.far && d==4, &mut metrics, check)?;
            }
            // Each term walks a contiguous channel, retaining signed order.
            // Interleave RGB just once, when the finished rows are written.
            let area = band.len() / 3;
            let (band_r, rest) = band.split_at_mut(area);
            let (band_g, band_b) = rest.split_at_mut(area);
            let band_ch: [&mut [f32]; 3] = [band_r, band_g, band_b];
            let mut pending: Option<(Term, Vec<f32>, usize)> = None;
            let mut spare_term: Vec<f32> = std::mem::take(&mut shared_scratch);
            let mut ready = std::collections::VecDeque::new();
            for (term_idx, &term) in self.terms.iter().enumerate() {
                if ready.is_empty() && term.grid.factor > 1 && let Some(gpu) = device {
                    let started = std::time::Instant::now();
                    ready = History::reduced_batch(gpu, &self.terms[term_idx..], &mut states[term_idx..],
                        &grids, y, end, self.pixels, check)?;
                    if !ready.is_empty() { metrics.batched += started.elapsed(); }
                }
                let state = &mut states[term_idx];
                let batched = ready.pop_front();
                let i = term.grid.factor.trailing_zeros() as usize;
                let cover = term.coverage(y,end,self.pixels).ok_or_else(||invalid("Invalid physical plan"))?;
                let term_buf = std::mem::take(&mut spare_term);
                let filtered = if let Some((prev_term, prev_filtered, prev_i)) = pending.take() {
                    let prev_bytes = (prev_filtered.capacity() as u64).saturating_mul(4);
                    let max_reuse = overlap_budget_bytes.saturating_sub(prev_bytes);
                    let cancel_flag = std::sync::atomic::AtomicBool::new(false);
                    let cancel_ref = &cancel_flag;
                    let prev_sums = &mut *band_ch[prev_term.channel as usize];
                    let prev_cols = &columns[prev_i];
                    let mut acc_res: io::Result<()> = Ok(());
                    let mut acc_done = std::time::Instant::now();
                    let mut wait_start = std::time::Instant::now();
                    let mut eval_res: io::Result<Vec<f32>> = Err(invalid("Invalid physical plan"));
                    rayon::in_place_scope(|s| {
                        let acc_res_ref = &mut acc_res;
                        let acc_done_ref = &mut acc_done;
                        let prev_slice = prev_filtered.as_slice();
                        s.spawn(move |_| {
                            let mut c = || cancel_ref.load(std::sync::atomic::Ordering::Relaxed);
                            *acc_res_ref = accumulate(prev_term, prev_slice, y, self.width, prev_sums, prev_cols, &mut c);
                            *acc_done_ref = std::time::Instant::now();
                        });
                        let mut bridged_check = || {
                            let stop = check();
                            if stop {
                                cancel_flag.store(true, std::sync::atomic::Ordering::Relaxed);
                            }
                            stop
                        };
                        eval_res = state.evaluate(term, &grids[i], y, cover, batched, term_buf, max_reuse, &mut bridged_check, &mut metrics, blur);
                        if eval_res.is_err() {
                            cancel_flag.store(true, std::sync::atomic::Ordering::Relaxed);
                        }
                        wait_start = std::time::Instant::now();
                    });
                    metrics.accumulation += acc_done.saturating_duration_since(wait_start);
                    let filtered = eval_res?;
                    acc_res?;
                    // Retain prev_filtered as scratch for the next term only if
                    // its capacity still fits together with `filtered`.
                    let cur_bytes = (filtered.capacity() as u64).saturating_mul(4);
                    if cur_bytes.saturating_add(prev_bytes) <= overlap_budget_bytes {
                        spare_term = prev_filtered;
                    }
                    filtered
                } else if let Some((first, rows, offset, packed)) = previous_tail.take() {
                    debug_assert_eq!(term_idx, 0);
                    let bytes = bytemuck::cast_slice(&packed[offset..offset + rows * stride]);
                    let mut written = Ok(0);
                    let filtered = rayon::in_place_scope(|scope| {
                        let (result, dst, proof) = (&mut written, &mut dst, &mut proof);
                        scope.spawn(move |_| *result = write_chunk(dst, proof, first, rows, bytes));
                        state.evaluate(term, &grids[i], y, cover, batched, term_buf,
                            term_slot_bytes, check, &mut metrics, blur)
                    })?;
                    metrics.bytes_written += written?;
                    spare_term = packed;
                    filtered
                } else {
                    state.evaluate(term, &grids[i], y, cover, batched, term_buf, term_slot_bytes, check, &mut metrics, blur)?
                };
                let next_fits = self.terms.get(term_idx + 1).is_some_and(|next| {
                    let next_rows = (end - y).div_ceil(next.grid.factor) + 2;
                    let next_bytes = u64::from(next.grid.width) * u64::from(next_rows) * 4;
                    let cur_bytes = (filtered.capacity() as u64).saturating_mul(4);
                    cur_bytes.saturating_add(next_bytes) <= overlap_budget_bytes
                });
                if next_fits {
                    // Drop spare_term if keeping both filtered and spare_term would
                    // exceed overlap_budget_bytes during the next iteration.
                    let cur_bytes = (filtered.capacity() as u64).saturating_mul(4);
                    let spare_bytes = (spare_term.capacity() as u64).saturating_mul(4);
                    if cur_bytes.saturating_add(spare_bytes) > overlap_budget_bytes {
                        spare_term = Vec::new();
                    }
                    pending = Some((term, filtered, i));
                } else {
                    spare_term = Vec::new();
                    let started = std::time::Instant::now();
                    accumulate(term, &filtered, y, self.width, band_ch[term.channel as usize], &columns[i], check)?;
                    metrics.accumulation += started.elapsed();
                    if (filtered.capacity() as u64).saturating_mul(4) <= term_slot_bytes {
                        spare_term = filtered;
                    }
                }
            }
            if (spare_term.capacity() as u64).saturating_mul(4) <= term_slot_bytes {
                shared_scratch = spare_term;
            }
            if let Some((prev_term, prev_filtered, prev_i)) = pending.take() {
                let started = std::time::Instant::now();
                accumulate(prev_term, &prev_filtered, y, self.width, band_ch[prev_term.channel as usize], &columns[prev_i], check)?;
                metrics.accumulation += started.elapsed();
                let prev_bytes = (prev_filtered.capacity() as u64).saturating_mul(4);
                if prev_bytes <= term_slot_bytes && prev_filtered.capacity() > shared_scratch.capacity() {
                    shared_scratch = prev_filtered;
                }
            }
            // Keep a small, sequential output buffer without a full second RGB
            // copy. Reuses shared_scratch (<= term_slot_bytes) strictly after
            // term/pending buffers are dropped so peak RAM is unchanged.
            let grid0 = &grids[0];
            let pack_chunk = |first: u32, chunk: &mut [f32]| -> bool {
                let n_chunk = chunk.len() / stride;
                let pack_row = |(index, row): (usize, &mut [f32])| -> bool {
                    let at = first + index as u32;
                    let source = grid0.row(at);
                    let base = (at - y) as usize * width_usize;
                    let mut all_finite = true;
                    for (x, (rgb, original)) in row.chunks_exact_mut(3).zip(source.chunks_exact(3)).enumerate() {
                        for c in 0..3 {
                            let acc = band[c * area + base + x];
                            let v = original[c] + scale[c] * acc.max(0.);
                            let lin = if renormalize { v * norm[c] } else { v };
                            let out = if emit_log10 {
                                fast_log10_f32(lin.max(1e-10_f32))
                            } else {
                                lin
                            };
                            if !acc.is_finite() || !lin.is_finite() || !out.is_finite() {
                                all_finite = false;
                            }
                            rgb[c] = out;
                        }
                    }
                    all_finite
                };
                if n_chunk >= 2 && width_usize >= 1024 {
                    chunk.par_chunks_exact_mut(stride).enumerate().all(pack_row)
                } else {
                    chunk.chunks_exact_mut(stride).enumerate().all(pack_row)
                }
            };
            let use_double = self.double_buf_output
                && rayon::current_num_threads() > 1
                && (end - y) as usize > self.out_chunk_rows;
            let chunk_floats = stride * self.out_chunk_rows;
            let need_floats = if use_double { chunk_floats * 2 } else { chunk_floats };
            if shared_scratch.capacity() < need_floats {
                drop(std::mem::take(&mut shared_scratch));
                shared_scratch = zeros(need_floats)?;
            } else if shared_scratch.len() < need_floats {
                shared_scratch.resize(need_floats, 0.);
            }
            if use_double {
                let (mut cur_buf, mut prev_buf) = shared_scratch[..chunk_floats * 2].split_at_mut(chunk_floats);
                let mut prev_ready: Option<(u32, usize)> = None;
                for first in (y..end).step_by(self.out_chunk_rows) {
                    cancelled(check)?;
                    let n_chunk = (end - first).min(self.out_chunk_rows as u32) as usize;
                    let cur_slice = &mut cur_buf[..n_chunk * stride];
                    let ok = if let Some((p_first, p_rows)) = prev_ready.take() {
                        let prev_bytes: &[u8] = bytemuck::cast_slice(&prev_buf[..p_rows * stride]);
                        let batch_plan = proof
                            .as_ref()
                            .filter(|p| p.can_batch_rows(p_first, p_rows as u32, prev_bytes.len()))
                            .map(|p| p.row_digest_plan());
                        let mut write_res: io::Result<()> = Ok(());
                        let mut digests = Vec::new();
                        let mut packed_ok = false;
                        rayon::in_place_scope(|s| {
                            let write_res_ref = &mut write_res;
                            let dst_ref = &mut dst;
                            s.spawn(move |_| {
                                *write_res_ref = dst_ref.write_all(prev_bytes);
                            });
                            if let Some((pw, pcw)) = batch_plan {
                                let digests_ref = &mut digests;
                                s.spawn(move |_| {
                                    *digests_ref = crate::film_log_reuse::hash_rows_parallel(pw, pcw, prev_bytes);
                                });
                            }
                            packed_ok = pack_chunk(first, cur_slice);
                        });
                        write_res?;
                        if batch_plan.is_some() {
                            if let Some(p) = proof.as_mut() {
                                p.commit_row_digests(p_first, p_rows as u32, &digests);
                            }
                        } else if let Some(p) = proof.as_mut() {
                            let row_bytes = stride * 4;
                            for (index, row_slice) in prev_bytes.chunks_exact(row_bytes).enumerate() {
                                p.record_row(p_first + index as u32, row_slice);
                            }
                        }
                        metrics.bytes_written += prev_bytes.len() as u64;
                        packed_ok
                    } else {
                        pack_chunk(first, cur_slice)
                    };
                    if !ok {
                        return Err(invalid("Nonfinite physical output"));
                    }
                    std::mem::swap(&mut cur_buf, &mut prev_buf);
                    prev_ready = Some((first, n_chunk));
                }
                if let Some((p_first, p_rows)) = prev_ready.take() {
                    cancelled(check)?;
                    // After every swap the most recent chunk alternates
                    // between the two identical halves of shared_scratch.
                    let odd = ((end - y) as usize).div_ceil(self.out_chunk_rows) % 2 != 0;
                    let offset = if odd { 0 } else { chunk_floats };
                    if end < self.height && shared_scratch.capacity() * 4 <= self.overlap_cap {
                        previous_tail = Some((p_first, p_rows, offset, std::mem::take(&mut shared_scratch)));
                    } else {
                        let bytes = bytemuck::cast_slice(&shared_scratch[offset..offset + p_rows * stride]);
                        metrics.bytes_written += write_chunk(&mut dst, &mut proof, p_first, p_rows, bytes)?;
                    }
                }
            } else {
                let output_rows = &mut shared_scratch[..chunk_floats];
                for first in (y..end).step_by(self.out_chunk_rows) {
                    cancelled(check)?;
                    let n_chunk = (end - first).min(self.out_chunk_rows as u32) as usize;
                    let chunk = &mut output_rows[..n_chunk * stride];
                    if !pack_chunk(first, chunk) {
                        return Err(invalid("Nonfinite physical output"));
                    }
                    let raw_bytes: &[u8] = bytemuck::cast_slice(chunk);
                    metrics.bytes_written += write_chunk(&mut dst, &mut proof, first, n_chunk, raw_bytes)?;
                }
            }
            #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
            if let Some(m) = mapped_input.as_mut() {
                let safe_row = if self.far {
                    grids[0].loaded.min(grids[2].loaded.saturating_mul(4))
                } else {
                    grids[0].loaded
                };
                m.release_before(u64::from(safe_row) * u64::from(self.width) * 12);
            }
        }
        cancelled(check)?;
        dst.flush()?;
        if metrics.bytes_written != bytes || metrics.directional_tiles != u64::from(self.calls) {
            return Err(invalid("Incomplete physical output"));
        }
        owner.1 = true;
        Ok((metrics, dst))
    }
}

#[cfg(all(test, not(feature="resource-audit"), target_endian="little"))]
mod tests {
    use super::*;
    use std::fs;

    struct Temp(std::path::PathBuf);
    impl Drop for Temp {
        fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
    }
    fn source(w:u32, h:u32) -> Temp {
        use std::sync::atomic::{AtomicUsize,Ordering};
        static SERIAL: AtomicUsize = AtomicUsize::new(0);
        let root = std::env::temp_dir().join(format!("physical-bands-{}-{}",std::process::id(),
            SERIAL.fetch_add(1,Ordering::Relaxed)));
        fs::create_dir(&root).unwrap();
        let mut f = File::create(root.join("in")).unwrap();
        for y in 0..h {
            let row:Vec<f32> = (0..w*3).map(|x| {
                if x==0 && y==0 || x==w*3-2 && y==h-1 || x==w && y==h/2 { 256. }
                else { ((x*43+y*83)%199) as f32 / 120. - 0.05 }
            }).collect();
            f.write_all(bytemuck::cast_slice(&row)).unwrap();
        }
        Temp(root)
    }

    fn film(mm:f64) -> [HalationComponentGpu;4] {
        spektrafilm_math::halation::back_reflection_components(120.,1.,1.,mm*1000./8192.)
            .map(|c|HalationComponentGpu { sigma_px:c.sigma_px.map(|v|v as f32),
                weight:c.weight.map(|v|v as f32) })
    }

    // End-point probes touch both limits of every kernel. This checks that
    // cropped dispatches see true image boundaries, even on the last band.
    fn probe(data:&[f32], w:u32, h:u32, sigma:f32, axis:Axis, start:u32, len:u32) -> Vec<f32> {
        let r = spektrafilm_gpu::back_reflection_fir_radius(sigma).unwrap() as i32;
        let (ow,oh) = if axis == Axis::Horizontal { (len,h) } else { (w,len) };
        let edge = |x:i32,n:i32| {
            if sigma >= 3. { return x.clamp(0,n-1) as usize; }
            let i=x.rem_euclid(2*n);
            i.min(2*n-1-i) as usize
        };
        let mut values = Vec::new();
        for y in 0..oh {
            for x in 0..ow {
                let at = |k:i32| if axis==Axis::Horizontal {
                    data[y as usize*w as usize+edge((x+start) as i32+k,w as i32)]
                } else {
                    data[edge((y+start) as i32+k,h as i32)*w as usize+x as usize]
                };
                values.push(at(-r)*0.1875 + at(0)*0.5 + at(r)*0.3125);
            }
        }
        values
    }

    #[test]
    fn streamed_psf_matches_scalar_spools_at_odd_seams_without_duplicate_fir_outputs() {
        let (mut pairs,mut singles)=(0,0);
        for (w,h,mm,normalize,far) in [
            (33,257,35.,true,false),(17,65,120.,false,false),(31,193,18.08,true,true),
            (7,129,8.,false,true),(43,127,35.,false,false),(1,1,120.,true,false)
        ] {
            let dir=source(w,h);
            let input=dir.0.join("in");
            let components=film(mm);
            let scale=[0.30,0.03,0.003];
            let expected=dir.0.join("disk");
            let old=super::super::physical(&input,&expected,w,h,&components,scale,
                normalize,65536,true,&mut ||false,&mut |v,w,h,sigma,axis,_,_| {
                    Ok(probe(v,w,h,sigma,axis,0,if axis==Axis::Horizontal { w } else { h }))
                }).unwrap();
            let mut plan=Bands::plan(w,h,&components,65536,true).unwrap();
            plan.rows=64;
            plan.far=far;
            plan.pixels=512; // force column splits as well as row splits
            plan.calls=plan.cost().unwrap().calls;
            let output=dir.0.join("stream");
            let mut computed=0;
            let new=plan.render(&input,&output,scale,normalize,&mut ||false,&mut |v,t| {
                assert!(v.len() as u64<=plan.pixels);
                let (w,h)=(t.width,t.height);
                if let Some([head,tail]) = t.pair {
                    assert!((h-head+t.kept)*w<=8*((PHYSICAL_AXIS_TAP_LIMIT/(2*t.radius+1)) & !3));
                    assert!(tail<=h-head);
                    let mut horizontal=v[..(w*head) as usize].to_vec();
                    horizontal.extend(probe(&v[(w*head) as usize..],w,h-head,t.sigma,
                        Axis::Horizontal,0,w));
                    let mut result=probe(&horizontal,w,h,t.sigma,Axis::Vertical,t.start,t.kept);
                    computed += result.len() + (w*(h-head)) as usize;
                    result.extend_from_slice(&horizontal[(w*(h-tail)) as usize..]);
                    pairs+=1;
                    Ok(result)
                } else {
                    let out=probe(v,w,h,t.sigma,t.axis,t.start,t.kept);
                    computed += out.len();
                    singles+=1;
                    Ok(out)
                }
            }).unwrap();
            let got=fs::read(&output).unwrap();
            let reference=fs::read(expected).unwrap();
            assert_eq!(got.len(),reference.len());
            assert_eq!(got.iter().zip(reference.iter()).position(|(a,b)|a!=b),None,
                "first differing byte at {w}x{h}, {mm} mm");
            assert_eq!(computed,plan.terms.iter().map(|t|(t.grid.width*t.grid.height*2)as usize).sum::<usize>());
            assert_eq!(new.bytes_written,u64::from(w)*u64::from(h)*12);
            assert_eq!(new.bytes_read,new.bytes_written*(1+u64::from(far)));
            assert!(new.bytes_read+new.bytes_written < old.bytes_read+old.bytes_written);
        }
        assert!(pairs>0 && singles>0);
    }

    #[test]
    fn budgets_and_cancellation_fences_for_50mp_bands() {
        // Every UI slider step and the exact default in both orientations.
        let mut count = 0;
        for i in 0..=201 {
            let mm = if i==201 {35.} else {f64::from(8.0f32 + 112.0*i as f32/200.)};
            for (w,h) in [(6144,8192),(8192,6144)] {
                let p = Bands::plan(w,h,&film(mm),1024*1024,true).unwrap();
                assert!(p.peak_bytes <= 272*MIB);
                assert!(p.calls>0);
                for &t in &p.terms {
                    let a=t.coverage(0,p.rows,p.pixels).unwrap();
                    let n=u64::from(t.grid.width)*u64::from(a.rows_per_call);
                    assert!(n<=p.pixels && n*u64::from(2*t.grid.radius+1)<=u64::from(PHYSICAL_AXIS_TAP_LIMIT));
                }
                if mm == 35. {
                    assert!(!p.far);
                    let cost = p.cost().unwrap();
                    eprintln!("PHYSICAL_BAND_PLAN {w}x{h} mm={mm} rows={} calls={} submits={} transfer={} bytes={}",
                        p.rows,p.calls,cost.submits,cost.samples*4,p.peak_bytes);
                }
                count += 1;
            }
        }
        assert_eq!(count,404);
        assert!(Bands::plan(6144,8192,&film(35.),2048,true).is_none());
        assert!(Bands::plan(6144,8192,&film(35.),1024*1024,false).is_none());
    }

    #[test]
    fn abandoned_band_never_leaves_or_clobbers_an_output() {
        let (w,h)=(33,129);
        let dir=source(w,h);
        let input=dir.0.join("in");
        let output=dir.0.join("out");
        let plan=Bands::plan(w,h,&film(35.),65536,true).unwrap();
        let interrupted=std::cell::Cell::new(false);
        let run=|mode|plan.render(&input,&output,[1.;3],true,&mut ||interrupted.get(),&mut |_,t| {
            let len = t.kept as usize * (if t.axis==Axis::Horizontal {t.height} else {t.width}) as usize
                + t.pair.map_or(0,|[_,tail]| (tail*t.width) as usize);
            if mode==1 { return Ok(vec![f32::NAN;len]); }
            if mode==4 { return Ok(vec![0.;len-1]); }
            if mode==2 { return Err(invalid("Injected backend failure")); }
            interrupted.set(true);
            Ok(vec![0.;len])
        });
        for mode in [1,2,4,3] {
            let err=run(mode).unwrap_err();
            if mode==3 { assert_eq!(err.kind(),io::ErrorKind::Interrupted); }
            else { assert_eq!(err.kind(),io::ErrorKind::InvalidInput); }
            assert!(!output.exists());
        }
        interrupted.set(false);
        fs::write(&output,b"unrelated").unwrap();
        assert_eq!(run(1).unwrap_err().kind(),io::ErrorKind::AlreadyExists);
        assert_eq!(fs::read(&output).unwrap(),b"unrelated");
    }

    #[test]
    #[ignore = "requires Vulkan adapter"]
    fn real_gpu_grouped_film_log_and_band_tail_are_bit_exact() {
        let gpu = WgpuBackend::new().expect("Vulkan adapter required");
        let (w, h, pixels) = (383, 513, 256 * 1024);
        let dir = source(w, h);
        let input = dir.0.join("in");
        let mut plan = Bands::plan(w, h, &film(35.), pixels, true).unwrap();
        plan.rows = 96;
        plan.calls = plan.cost().unwrap().calls;
        // Test both half-buffer parities and a partial last band.
        for rows in [16, 20] {
            plan.out_chunk_rows = rows;
            let run = |batched: bool| {
                let path = dir.0.join(format!("out-{batched}-{rows}"));
                let _scope = gpu.export_physical_scope();
                let before = gpu.thread_submits();
                let (metrics, file) = plan.render_film_log(&input, &path, [0.30, 0.03, 0.003],
                    true, None, batched.then_some(&gpu), &mut || false, &mut |v, t, ready| {
                        if let Some(data) = ready { return Ok(data); }
                        gpu.export_physical_blur_axis(v, t.width, t.height, t.sigma,
                            t.axis == Axis::Horizontal, [t.start, t.kept], t.pair, pixels * 64 + MIB,
                            &mut || true, (t.component, t.channel))
                            .ok_or_else(|| invalid("single dispatch failed"))
                    }).unwrap();
                drop(file);
                assert_eq!(metrics.bytes_written, u64::from(w) * u64::from(h) * 12);
                (gpu.thread_submits() - before, fs::read(path).unwrap())
            };
            let (reference, plain) = run(false);
            let (batched, grouped) = run(true);
            assert!(batched < reference, "no submissions eliminated ({batched}/{reference})");
            assert_eq!(plain.len(), grouped.len());
            assert_eq!(plain.iter().zip(grouped).position(|(a,b)| *a != b), None);
        }
    }

    #[test]
    #[ignore="requires real Vulkan adapter"]
    fn real_gpu_streamed_physical_matches_spools() {
        compare_to_spools(173,257,65536,true);
    }

    #[test]
    #[ignore="requires Vulkan and at least 3 GiB of scratch space"]
    fn real_gpu_50mp_physical_bands_match_separate_spools() {
        compare_to_spools(6144,8192,1024*1024,false);
    }

    fn compare_to_spools(w:u32,h:u32,pixels:u64,force_split:bool) {
        let gpu=spektrafilm_gpu::wgpu_backend::WgpuBackend::new().expect("Vulkan adapter required");
        let components=film(35.);
        let dir=source(w,h);
        let input=dir.0.join("in");
        let old=dir.0.join("old");
        let new=dir.0.join("new");
        let mut p=Bands::plan(w,h,&components,pixels,true).unwrap();
        if force_split {
            p.rows=64;
            p.pixels=16*1024; // force paired and ordinary strips on the same frame
            p.calls=p.cost().unwrap().calls;
        }
        let budget=pixels*64+MIB;
        let scale=[0.3,0.03,0.003];
        let t=std::time::Instant::now();
        let a=super::super::physical(&input,&old,w,h,&components,scale,true,pixels,true,
            &mut ||false,&mut |v,w,h,sigma,axis,_,_|gpu.physical_blur_axis(v,w,h,sigma,
                axis==Axis::Horizontal,budget,&mut ||true).ok_or_else(||invalid("axis failed"))).unwrap();
        let ta=t.elapsed();
        eprintln!("PHYSICAL_SPOOLS {w}x{h} disk={ta:?} calls={}",a.directional_tiles);
        let t=std::time::Instant::now();
        let before=gpu.thread_submits();
        let _scope=gpu.preview_constants_scope();
        let (mut pairs,mut singles,mut overlap)=(0,0,0);
        let mut samples=0u64;
        let b=p.render(&input,&new,scale,true,&mut ||false,&mut |v,t| {
            if let Some([head,_])=t.pair {
                pairs+=1;
                if head>0 { overlap+=1; }
            } else { singles+=1; }
            let out=gpu.export_physical_blur_axis(v,t.width,t.height,t.sigma,t.axis==Axis::Horizontal,
                [t.start,t.kept],t.pair,budget,&mut ||true,(t.component,t.channel))
                .ok_or_else(||invalid("windowed axis failed"))?;
            samples+=(v.len()+out.len()) as u64;
            Ok(out)
        }).unwrap();
        let tb=t.elapsed();
        let cost=p.cost().unwrap();
        assert_eq!(samples,cost.samples);
        assert_eq!(gpu.thread_submits()-before,u64::from(cost.submits));
        assert!(pairs>0 && (!force_split || singles>0) && overlap>0);
        let mut old=File::open(old).unwrap();
        let mut new=File::open(new).unwrap();
        let bytes=u64::from(w)*u64::from(h)*12;
        let mut expected=vec![0u8;MIB as usize];
        let mut got=vec![0u8;expected.len()];
        assert_eq!(old.metadata().unwrap().len(),bytes);
        assert_eq!(new.metadata().unwrap().len(),bytes);
        for at in (0..bytes).step_by(expected.len()) {
            let n=(bytes-at).min(MIB) as usize;
            old.read_exact(&mut expected[..n]).unwrap();
            new.read_exact(&mut got[..n]).unwrap();
            let mismatch=expected[..n].iter().zip(&got[..n]).position(|(x,y)|x!=y);
            assert_eq!(mismatch.map(|i|at+i as u64),None,"first differing byte");
        }
        eprintln!("PHYSICAL_VULKAN_AB {w}x{h} disk={ta:?} bands={tb:?} pairs={pairs} singles={singles} carried={overlap} disk_io={} bands_io={} transfer={} submits={} exact_bytes={bytes}",
            a.bytes_read+a.bytes_written,b.bytes_read+b.bytes_written,samples*4,cost.submits);
    }

    #[test]
    fn render_film_log_matches_render_plus_log10_and_proof() {
        for (w, h, mm, normalize) in [(33, 129, 35., true), (43, 97, 18.08, false), (17, 65, 120., true)] {
            let dir = source(w, h);
            let input = dir.0.join("in");
            let linear_out = dir.0.join("lin");
            let log_out = dir.0.join("log");
            let components = film(mm);
            let scale = [0.30, 0.03, 0.003];
            let mut plan = Bands::plan(w, h, &components, 65536, true).unwrap();
            plan.rows = 32;
            plan.pixels = 512;
            plan.calls = plan.cost().unwrap().calls;
            let mut run_probe = |v: &[f32], t: Dispatch| {
                if let Some([head, tail]) = t.pair {
                    let mut horizontal = v[..(t.width * head) as usize].to_vec();
                    horizontal.extend(probe(&v[(t.width * head) as usize..], t.width, t.height - head, t.sigma, Axis::Horizontal, 0, t.width));
                    let mut result = probe(&horizontal, t.width, t.height, t.sigma, Axis::Vertical, t.start, t.kept);
                    result.extend_from_slice(&horizontal[(t.width * (t.height - tail)) as usize..]);
                    Ok(result)
                } else {
                    Ok(probe(v, t.width, t.height, t.sigma, t.axis, t.start, t.kept))
                }
            };
            plan.render(&input, &linear_out, scale, normalize, &mut || false, &mut run_probe).unwrap();
            let (_metrics, file) = plan.render_film_log(&input, &log_out, scale, normalize, None, None, &mut || false, &mut |v, j, _| run_probe(v, j)).unwrap();
            file.sync_all().unwrap();
            drop(file);
            let lin_bytes = fs::read(&linear_out).unwrap();
            let log_bytes = fs::read(&log_out).unwrap();
            assert_eq!(lin_bytes.len(), log_bytes.len());
            const INV_LN10: f32 = 1.0_f32 / std::f32::consts::LN_10;
            let mut max_err_f64 = 0.0_f64;
            let mut max_err_f32 = 0.0_f32;
            for (i, (lb, gb)) in lin_bytes.chunks_exact(4).zip(log_bytes.chunks_exact(4)).enumerate() {
                let lin = f32::from_le_bytes(lb.try_into().unwrap());
                let clamped = lin.max(1e-10_f32);
                let expected = clamped.ln() * INV_LN10;
                let expected_f64 = f64::from(clamped).log10();
                let got = f32::from_le_bytes(gb.try_into().unwrap());
                assert!(got.is_finite(), "non-finite at sample {i} ({w}x{h} {mm}mm)");
                let err_f64 = (f64::from(got) - expected_f64).abs();
                let err_f32 = (got - expected).abs();
                max_err_f64 = max_err_f64.max(err_f64);
                max_err_f32 = max_err_f32.max(err_f32);
                assert!(err_f64 <= 6e-7, "f64 err {err_f64} at sample {i} ({w}x{h} {mm}mm)");
                assert!(err_f32 <= 1e-6, "f32 err {err_f32} at sample {i} ({w}x{h} {mm}mm)");
            }
            assert!(max_err_f64 <= 6e-7 && max_err_f32 <= 1e-6);
        }
    }

    #[test]
    fn fast_log10_f32_accuracy_and_monotonicity() {
        let mut prev = f32::NEG_INFINITY;
        let mut max_err = 0.0_f64;
        // Dense sweep across [1e-10, 1e7] covering every exponent decade and mantissa boundary.
        for exp in -34i32..=24 {
            let base = 2.0_f32.powi(exp);
            for step in 0..2048u32 {
                let x = base * (1.0 + step as f32 / 2048.0);
                if x < 1e-10 || x > 1e7 { continue; }
                let got = fast_log10_f32(x);
                assert!(got.is_finite());
                assert!(got >= prev, "non-monotonic at x={x}: {got} < {prev}");
                prev = got;
                let err = (f64::from(got) - f64::from(x).log10()).abs();
                max_err = max_err.max(err);
                assert!(err <= 6e-7, "err {err} at x={x}");
            }
        }
        for &exact in &[1e-10_f32, 1e-6, 1e-3, 0.1, 0.5, 1.0, 2.0, 10.0, 100.0, 1000.0, 1e6] {
            let err = (f64::from(fast_log10_f32(exact)) - f64::from(exact).log10()).abs();
            assert!(err <= 6e-7, "exact probe err {err} at {exact}");
        }
        assert!(max_err <= 6e-7);
    }
}
