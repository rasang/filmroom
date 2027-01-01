//! The settled HD pass has to return every FilmLog pixel. Borrow this exact
//! allocation for full-resolution ScatteredRaw first. Then consume it in
//! raster order, saving only the upper and left dependencies of future cells.
//! This never runs on the quick frame or an original-grid proof.
use super::{Area, BOX_CACHE, Grid, PATCH, Pass, copy_rgb, zeros};

// Saved strips, including both top owners during the row transition, and
// the full 4x box lattice must fit in the existing 16 MiB box allowance.
// The current expanded raw tile is the normal physical worker allocation.
#[derive(Clone, Copy)]
struct Layout {
    full: [u32; 2],
    halo: u32,
    step: u32,
    strips: usize,
}

impl Layout {
    fn new(full: [u32; 2], raw: u32, step: u32) -> Option<Self> {
        let [w, h] = full;
        if w.min(h) == 0 || w.max(h) > 3072 || step > PATCH || step == 0 || step % 4 != 0 || raw > 76 {
            return None;
        }
        let halo = raw.div_ceil(4) * 4;
        if halo > step { return None; }
        let strips = (2 * w + step) as usize * halo as usize * 12;
        (strips <= BOX_CACHE).then_some(Self { full, halo, step, strips })
    }

    fn frame(self) -> Area {
        Area { x: 0, y: 0, w: self.full[0], h: self.full[1] }
    }

    fn transform(self, pixels: &mut [f32], mut consume: impl FnMut(Area, Area, &[f32]) -> Option<Vec<f32>>) -> Option<()> {
        let frame = self.frame();
        if pixels.len() != frame.len() * 3 { return None; }
        let mut upper = zeros((frame.w * self.halo * 3) as usize)?;
        let mut lower = zeros(upper.len())?;
        let mut left = zeros((self.step * self.halo * 3) as usize)?;
        if (upper.capacity() + lower.capacity() + left.capacity()) * 4 > self.strips {
            return None;
        }
        let mut raw = Vec::new();
        for y in (0..frame.h).step_by(self.step as usize) {
            let h = self.step.min(frame.h - y);
            // Save only what the next row will need, before overwriting
            // any columns in this band. An interior band is always full.
            if y + h < frame.h {
                let band = Area { x: 0, y: y+h-self.halo, w: frame.w, h: self.halo };
                copy_rgb(pixels, frame, &mut lower, band);
            }
            for x in (0..frame.w).step_by(self.step as usize) {
                let cell = Area { x, y, w: self.step.min(frame.w - x), h };
                let source = cell.expand(self.halo, self.full);
                let need = source.len() * 3;
                if raw.capacity() < need {
                    drop(std::mem::take(&mut raw));
                    raw = zeros(need)?;
                } else {
                    raw.clear();
                    raw.resize(need, 0.0);
                }
                copy_rgb(pixels, frame, &mut raw, source);
                if y != 0 && self.halo != 0 {
                    let band = Area { x: 0, y: y-self.halo, w: frame.w, h: self.halo };
                    copy_rgb(&upper, band, &mut raw, source);
                }
                if x != 0 && self.halo != 0 {
                    let side = Area { x: x-self.halo, y, w: self.halo, h };
                    copy_rgb(&left, side, &mut raw, source);
                }
                if cell.end_x() < frame.w && self.halo != 0 {
                    let side = Area { x: cell.end_x()-self.halo, y, w: self.halo, h };
                    copy_rgb(pixels, frame, &mut left, side);
                }
                let result = consume(cell, source, &raw)?;
                if result.len() != cell.len()*3 { return None; }
                copy_rgb(&result, cell, pixels, frame);
            }
            std::mem::swap(&mut upper, &mut lower);
        }
        Some(())
    }
}

// Same RGB accumulation order and reciprocal as preview_scatter_boxes.wgsl.
// The last row/column use their true populations, including 1x1 boxes.
fn reduce_frame(src: &[f32], frame: Area, check: &mut dyn FnMut() -> bool) -> Option<Vec<f32>> {
    let grid = frame.quarter();
    if !check() { return None; }
    let mut boxes = zeros(grid.len()*3)?;
    let row_floats = grid.w as usize * 3;
    let reduce_rows = |y0: u32, dst: &mut [f32]| -> bool {
        let rows = (dst.len() / row_floats) as u32;
        let mut ok = true;
        for local_y in 0..rows {
            let y = y0 + local_y;
            let bottom = (y*4+4).min(frame.h);
            let out_row = &mut dst[local_y as usize * row_floats..(local_y as usize + 1) * row_floats];
            for x in 0..grid.w {
                let right = (x*4+4).min(frame.w);
                let mut rgb = [0.0f32; 3];
                for j in y*4..bottom {
                    let start = frame.index(x*4, j)*3;
                    for v in src[start..start+((right-x*4)*3) as usize].chunks_exact(3) {
                        for c in 0..3 { rgb[c] += v[c]; }
                    }
                }
                let inv = 1.0 / ((bottom-y*4)*(right-x*4)) as f32;
                let dst_i = x as usize * 3;
                for c in 0..3 {
                    let val = rgb[c] * inv;
                    ok &= val.is_finite();
                    out_row[dst_i+c] = val;
                }
            }
        }
        ok
    };
    let bands = spektrafilm_gpu::PreviewBands::for_pixels(frame.len());
    let stripes = bands.stripes();
    if stripes > 1 && grid.h >= stripes as u32 * 2 {
        use std::sync::atomic::{AtomicBool, Ordering};
        let rows_per = (grid.h as usize).div_ceil(stripes);
        let finite = AtomicBool::new(true);
        let items: Vec<(u32, &mut [f32])> = boxes
            .chunks_mut(rows_per * row_floats)
            .enumerate()
            .map(|(i, sl)| ((i * rows_per) as u32, sl))
            .collect();
        bands.run_many(items, |(y0, sl)| {
            if !reduce_rows(y0, sl) {
                finite.store(false, Ordering::Relaxed);
            }
        });
        if !check() || !finite.load(Ordering::Relaxed) {
            return None;
        }
        return Some(boxes);
    }
    for y in 0..grid.h {
        if !check() { return None; }
        let start = y as usize * row_floats;
        if !reduce_rows(y, &mut boxes[start..start + row_floats]) {
            return None;
        }
    }
    Some(boxes)
}

impl Pass<'_> {
    // The optional fast path is selected before issuing work. A failed
    // dispatch or cancellation never authorizes a second attempt.
    pub(super) fn settled(&mut self, step: u32, quarter: bool, out: &mut [f32]) -> Option<bool> {
        let Some(layout) = Layout::new(self.full, self.raw_halo, step) else { return Some(false); };
        let frame = layout.frame();
        let side = self.side.saturating_sub(2*self.scatter_halo) / 4 * 4;
        let bytes = if quarter { frame.quarter().len()*12 } else { 0 };
        if side < step || layout.strips + bytes > BOX_CACHE || self.schedule.log_bytes != 0 {
            return Some(false);
        }
        for cell in Grid::fixed(side).cells(frame, self.full) {
            if !(self.check)() { return None; }
            let raw = self.scatter(cell, false)?;
            copy_rgb(&raw, cell, out, frame);
        }
        if quarter {
            let values = reduce_frame(out, frame, self.check)?;
            if values.capacity()*4 > bytes { return None; }
            self.full_boxes = Some(values);
        }
        // The streamed HD worker owns no persistent log LRU and no
        // quarter-tile copies. Only unused box bytes may hold filtered rows.
        self.schedule.row_bytes = (BOX_CACHE - layout.strips - bytes).min(4 << 20);
        layout.transform(out, |cell, source, raw| {
            if !(self.check)() { return None; }
            let result = self.finish_raw(cell, source, raw)?;
            if !(self.check)() || !spektrafilm_gpu::finite_f32(&result) { return None; }
            self.work.film_log_blocks += 1;
            self.work.film_log_pixels += cell.len() as u64;
            Some(result)
        })?;
        Some(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settled_reuses_scatter_without_reading_overwritten_pixels() {
        for [w,h] in [[411,479],[72,191],[517,516],[33,1],[4,224]] {
            let src:Vec<_>=(0..w*h*3).map(|i|((i*13+17)%703) as f32/93.-2.).collect();
            for (step,radius) in [(80,76),(160,7),(64,0),(512,57)] {
                let layout=Layout::new([w,h],radius,step).unwrap();
                let mut out=src.clone();
                layout.transform(&mut out,|cell,source,data|{
                    assert_eq!(source,cell.expand(radius,[w,h]).aligned([w,h],4));
                    for y in source.y..source.end_y() {
                        let i=(y*w+source.x) as usize*3;
                        let j=source.index(source.x,y)*3;
                        let n=source.w as usize*3;
                        assert_eq!(&data[j..j+n],&src[i..i+n]);
                    }
                    Some(vec![-99.;cell.len()*3])
                }).unwrap();
                assert!(out.iter().all(|v|*v == -99.));
                let mut calls=0;
                assert!(layout.transform(&mut out,|_,_,_|{calls+=1;None}).is_none());
                assert_eq!(calls,1);
            }
            let frame=Area{x:0,y:0,w,h};
            let boxes=reduce_frame(&src,frame,&mut ||true).unwrap();
            let q=frame.quarter();
            for y in 0..q.h { for x in 0..q.w { for c in 0..3 {
                assert_eq!(boxes[q.index(x,y)*3+c].to_bits(),super::super::reduce(&src,frame,x,y,4,c).to_bits());
            }}}
            assert!(reduce_frame(&src,frame,&mut ||false).is_none());
        }
        let worst=Layout::new([3072,3072],76,512).unwrap();
        assert!(worst.strips+worst.frame().quarter().len()*12<=BOX_CACHE);
        assert!(Layout::new([3073,2001],76,512).is_none());
        assert!(Layout::new([3072,2001],76,72).is_none());
    }
}
