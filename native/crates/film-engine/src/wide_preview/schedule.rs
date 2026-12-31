//! Keep one immutable lattice per session. A shifted **cache** origin does
//! not change source coordinates, physical kernels or the global 4x grid.
use super::{Area, BOX_CACHE, PATCH};
#[cfg(test)]
use super::{COMPACT_SIDE,MIB,SIDE};
use std::collections::VecDeque;

#[derive(Clone, Copy, Debug)]
pub(super) struct Grid {
    step: [u32; 2],
    // Distance from the start of the first (clipped) cell to coordinate 0.
    shift: [u32; 2],
    // Cuts use lattice units (4 source pixels for FilmLog, 1 box on
    // the reduced lattice). Only a true image edge may clip a unit.
    cuts: [Option<[u32;6]>;2],
    unit: [u32;2],
}

impl Grid {
    pub(super) fn fixed(step: u32) -> Self {
        Self { step:[step;2], shift:[0;2],cuts:[None;2],unit:[1;2] }
    }

    fn index(&self, p:u32, axis:usize)->u32 {
        let step=self.step[axis];
        if let Some(cuts)=self.cuts[axis] {
            let step=step/self.unit[axis];
            let p=p/self.unit[axis];
            let mut offset=0;
            for span in cuts.windows(2) {
                let length=span[1]-span[0];
                let n=length.div_ceil(step);
                if p<span[1] {
                    return offset+(u64::from(p-span[0])*u64::from(n)/u64::from(length)) as u32;
                }
                offset+=n;
            }
            return offset;
        }
        (p+self.shift[axis])/step
    }

    fn axes(self, a: Area) -> [std::ops::RangeInclusive<u32>; 2] {
        [self.index(a.x,0)..=self.index(a.end_x()-1,0),self.index(a.y,1)..=self.index(a.end_y()-1,1)]
    }

    fn edge(self, i: u32, axis: usize, full: [u32; 2]) -> u32 {
        if let Some(cuts)=self.cuts[axis] {
            let step=self.step[axis]/self.unit[axis];
            let mut left=i;
            for span in cuts.windows(2) {
                let length=span[1]-span[0];
                let n=length.div_ceil(step);
                if left<n {
                    let edge=span[0]+(u64::from(left)*u64::from(length)).div_ceil(u64::from(n)) as u32;
                    return (edge*self.unit[axis]).min(full[axis]);
                }
                left-=n;
            }
            return full[axis];
        }
        (i * self.step[axis]).saturating_sub(self.shift[axis]).min(full[axis])
    }

    pub(super) fn cells(self, a: Area, full: [u32; 2]) -> impl Iterator<Item = Area> {
        let [xs, ys] = self.axes(a);
        ys.flat_map(move |j| {
            let y = self.edge(j, 1, full);
            let h = self.edge(j + 1, 1, full) - y;
            xs.clone().map(move |i| {
                let x = self.edge(i, 0, full);
                Area { x, y, w: self.edge(i + 1, 0, full) - x, h }
            })
        })
    }

    fn extent(self, a: Area, full: [u32; 2]) -> Area {
        let [xs, ys] = self.axes(a);
        let x = self.edge(*xs.start(), 0, full);
        let y = self.edge(*ys.start(), 1, full);
        Area {
            x, y,
            w: self.edge(*xs.end() + 1, 0, full) - x,
            h: self.edge(*ys.end() + 1, 1, full) - y,
        }
    }

    // Sum actual expanded input lengths, including repeated margins and the
    // true first/last photo boundaries. Differences on x and y are separable.
    fn cost(self, a: Area, axis: usize, full: [u32; 2], halo: u32) -> [u32; 3] {
        let span = &self.axes(a)[axis];
        let start = self.edge(*span.start(), axis, full);
        let end = self.edge(*span.end() + 1, axis, full);
        let expanded = span.clone().map(|i| {
            let lo = self.edge(i, axis, full).saturating_sub(halo);
            let hi = (self.edge(i + 1, axis, full) + halo).min(full[axis]);
            hi - lo
        }).sum::<u32>();
        [*span.end() - *span.start() + 1, end - start, expanded]
    }

    // Grow only the core, never the convolution support. Compare the actual
    // scatter/RGB source pixels, not just how many dispatches we can remove.
    // Keep both proof and projected fill bounded. Do this once per session.
    fn widen(mut self, max_step: u32, quantum: u32, full: [u32; 2],
        proof: Area, visible: Area, halo: u32, boxes: bool) -> Self {
        for axis in 0..2 {
            let measure = |g: Self| {
                let [n, p, a] = g.cost(proof, axis, full, halo);
                let [m, q, b] = g.cost(visible, axis, full, halo);
                [n, m, a, b, p, q]
            };
            let first = measure(self);
            let mut best = first;
            // Growing log cores may trade a little more stored output for
            // less source work. Do not make this trade for shared box rows.
            let guards = if boxes { 6 } else { 4 };
            if boxes {
                // One uniform shift can waste a whole row or column on
                // opposite ends of the proof and the projected fill. Anchor
                // both boundaries, including at odd clipped image edges.
                let mut cuts=[0,[proof.x,proof.y][axis],[proof.end_x(),proof.end_y()][axis],
                    [visible.x,visible.y][axis],[visible.end_x(),visible.end_y()][axis],full[axis]];
                cuts.sort_unstable();
                let mut packed=self;
                packed.cuts[axis]=Some(cuts);
                packed.step[axis]=max_step;
                let cost=measure(packed);
                if cost<best && cost.iter().zip(first).all(|(n,limit)|*n<=limit) {
                    self=packed;
                    continue;
                }
            }
            for pitch in ((self.step[axis]+quantum)..=max_step).step_by(quantum as usize) {
                for a in [proof,visible] {
                    let start = [a.x,a.y][axis];
                    let end = [a.end_x(),a.end_y()][axis];
                    for anchor in [start/quantum*quantum,end.div_ceil(quantum)*quantum] {
                        let mut candidate = self;
                        candidate.step[axis] = pitch;
                        candidate.shift[axis] = (pitch - anchor % pitch) % pitch;
                        let cost = measure(candidate);
                        if cost < best && cost[..guards].iter().zip(first).all(|(n,limit)| *n<=limit) {
                            best=cost;
                            self=candidate;
                        }
                    }
                }
            }
        }
        self
    }

    // Uniform steps can cover both edges of the proof, or both edges of
    // the visible union, but usually not both. Partition those spans in
    // exact 4x units. Require a Pareto improvement for the proof and the
    // complete predicted fill, never introducing a tiny interior strip.
    fn tighten(mut self, full:[u32;2], proof:Area, visible:Area, step:u32, halo:u32)->Self {
        if step < 32 || step%4 != 0 { return self; }
        for axis in 0..2 {
            let bounds=|a:Area| ([a.x,a.y][axis]/4,[a.end_x(),a.end_y()][axis].div_ceil(4));
            let (x,y)=bounds(proof);
            let (v,w)=bounds(visible);
            let end=full[axis].div_ceil(4);
            if x<v || y>w {continue;}
            let score=|grid:Self| {
                let [n,p,a]=grid.cost(proof,axis,full,halo);
                let [m,q,b]=grid.cost(visible,axis,full,halo);
                [n,m,a,b,p,q]
            };
            let baseline=score(self);
            let mut best=baseline;
            for cuts in [[0,v,x,y,w,end],[0,v,v,w,w,end],[0,x,x,y,y,end]] {
                if cuts.windows(2).any(|p|p[0]!=p[1] && p[0]!=0 && p[1]!=end &&
                    (p[1]-p[0])*8<step) { continue; }
                let mut grid=self;
                grid.step[axis]=step;
                grid.unit[axis]=4;
                grid.cuts[axis]=Some(cuts);
                let cost=score(grid);
                if cost<best && cost.iter().zip(baseline).all(|(n,limit)|*n<=limit)
                    && [proof,visible].into_iter().all(|area| {
                        let inner=grid.extent(area,full);
                        inner.clip(self.extent(area,full))==inner
                    })
                {
                    self=grid;
                    best=cost;
                }
            }
        }
        self
    }

    // Each axis must improve (or match) both count and work, including
    // clipping. Check the proof and the projected union independently.
    fn choose(step: u32, quantum: u32, full: [u32; 2], proof: Area, visible: Area, halo: u32) -> Self {
        let mut grid = Self::fixed(step);
        for axis in 0..2 {
            let measure = |grid: Self| {
                let [n, p, a] = grid.cost(proof, axis, full, halo);
                let [m, q, b] = grid.cost(visible, axis, full, halo);
                [n, p, a, m, q, b]
            };
            let mut score = measure(grid);
            let packed = |a: Area| {
                let extent = [a.w, a.h][axis];
                let n = extent.div_ceil(step);
                // Never produce tiny cells when the viewport is small.
                let minimum = (step * 7 / 8).div_ceil(quantum) * quantum;
                (extent.div_ceil(n).div_ceil(quantum) * quantum).max(minimum)
            };
            for pitch in [step, packed(proof), packed(visible)] {
                for a in [proof, visible] {
                    let start = [a.x, a.y][axis];
                    let end = [a.end_x(), a.end_y()][axis];
                    for anchor in [start / quantum * quantum, end.div_ceil(quantum) * quantum] {
                        let mut test = grid;
                        test.step[axis] = pitch;
                        test.shift[axis] = (pitch - anchor % pitch) % pitch;
                        let next = measure(test);
                        if next != score && next.iter().zip(score).all(|(new, old)| *new <= old) {
                            grid = test;
                            score = next;
                        }
                    }
                }
            }
        }
        grid
    }
}

#[derive(Clone, Copy)]
pub(super) struct Schedule {
    pub log: Grid,
    pub boxes: Grid,
    pub log_bytes: usize,
    pub box_bytes: usize,
    pub row_bytes: usize,
}

impl Schedule {
    pub(super) fn ordinary(full: [u32;2], base: u32, proof: Area, initial: Option<Area>,
        radius: u32, side: u32, limit: usize) -> Self {
        let visible=initial.filter(|v|v.clip(proof).len()>0).unwrap_or(proof);
        let step=(side-2*radius).min(PATCH)/4*4;
        let log=Grid::choose(base,4,full,proof,visible,radius)
            .widen(step,4,full,proof,visible,radius,false);
        let log=if initial.is_some() && crate::preview_experiment::unified() {
            log.tighten(full,proof,visible,step,radius)
        } else {log};
        Self{log,boxes:Grid::fixed(128),log_bytes:limit,box_bytes:0,row_bytes:0}
    }

    #[allow(clippy::too_many_arguments)]
    pub(super) fn plan(
        full: [u32; 2], step: u32, proof: Area, initial: Option<Area>,
        radius: Option<u32>, scatter_halo: u32, limit: usize, side: u32,
    ) -> Self {
        // A stale viewport can be superseded by the latest gesture center.
        let visible = initial.filter(|a| a.clip(proof).len() > 0).unwrap_or(proof);
        let log = Grid::choose(step, 4, full, proof, visible, scatter_halo + 80);
        let size = full.map(|v| v.div_ceil(4));
        let grid_step = (side - 2 * scatter_halo).min(PATCH) / 4;
        let mut boxes = Grid::fixed(grid_step);
        let mut box_bytes = BOX_CACHE;
        let mut row_bytes = 0;
        if let Some(r) = radius {
            // Include both interpolation neighbours at the edge of each
            // reduced interval. Every scatter job still reads its true halo.
            let need = |a: Area| {
                let b = log.extent(a, full);
                let rect = Area {
                    x: b.x / 4, y: b.y / 4,
                    w: b.end_x().div_ceil(4) - b.x / 4,
                    h: b.end_y().div_ceil(4) - b.y / 4,
                };
                rect.expand(r + 1, size)
            };
            let first = need(proof);
            let view = need(visible);
            boxes = Grid::choose(grid_step, 1, size, first, view, scatter_halo.div_ceil(4));
            if initial.is_some() && crate::preview_experiment::v18() {
                // The box endpoint returns only a quarter-grid image. It can
                // spend the admitted envelope on scatter plus its own halo.
                boxes = boxes.widen((side-2*scatter_halo)/4, 1, size,
                    first,view,scatter_halo.div_ceil(4),true);
            }
            // Charge at most the previous 36 MiB box ceiling. The same
            // total capacity covers all three LRUs, including at 8 mm.
            let estimate = boxes.extent(first, size).len().max(boxes.extent(view, size).len()) * 12;
            box_bytes = estimate.clamp(BOX_CACHE, BOX_CACHE + limit.min(20 << 20));
            // If the largest possible quarter-grid job always keeps its
            // intermediate on the device, no narrower component can read
            // or populate the host rows. Leave those bytes to FilmLog.
            let dst = step.div_ceil(4) + 2;
            let src = dst.saturating_add(r.saturating_mul(2));
            let resident = initial.is_some() && crate::preview_experiment::unified()
                && crate::preview_experiment::transport()
                && spektrafilm_gpu::wgpu_backend::WgpuBackend::preview_resident_pair_fits(
                    [src;2], [dst;2], r);
            if !resident {
                let free = BOX_CACHE + limit - box_bytes;
                row_bytes = free.saturating_sub(9 * step as usize * step as usize * 12).min(4 << 20);
            }
        }
        // Keep the existing box plan. Tightening admits only a subset of
        // each old footprint, so the estimate still holds for every axis.
        let log=if initial.is_some() && crate::preview_experiment::unified() {
            log.tighten(full,proof,visible,step,scatter_halo+80)
        } else {log};
        Self {
            log, boxes, log_bytes: BOX_CACHE + limit - box_bytes - row_bytes, box_bytes, row_bytes,
        }
    }
}

struct Surface {
    key: [u32; 3],
    rect: Area,
    values: Vec<f32>,
}

// Only wide strip jobs have CPU-visible horizontal output. Keep the last
// complete stripe per x interval and component. Mapped device buffers and
// partial/cancelled jobs never enter this cache.
#[derive(Default)]
pub(super) struct Rows {
    items: VecDeque<Surface>,
    bytes: usize,
}

impl Rows {
    pub(super) fn read(&self, key: [u32; 3], target: Area, out: &mut [f32]) -> (u32, u32) {
        for surface in &self.items {
            let prior = surface.rect;
            if key != surface.key || target.x != prior.x || target.w != prior.w { continue; }
            let start = prior.y.max(target.y);
            let end = prior.end_y().min(target.end_y());
            if start < end {
                let i = prior.index(target.x, start);
                let j = target.index(target.x, start);
                let n = (end - start) as usize * target.w as usize;
                out[j..j+n].copy_from_slice(&surface.values[i..i+n]);
                return (start, end);
            }
        }
        (target.y, target.y)
    }

    pub(super) fn save(&mut self, key: [u32; 3], rect: Area, values: Vec<f32>, limit: usize) {
        let n = values.capacity() * 4;
        if n > limit || rect.len() != values.len() { return; }
        if let Some(i) = self.items.iter().position(|v|
            key == v.key && rect.x == v.rect.x && rect.w == v.rect.w)
            && let Some(old) = self.items.remove(i)
        {
            self.bytes -= old.values.capacity() * 4;
        }
        while self.bytes + n > limit || self.items.len() >= 32 {
            if let Some(old) = self.items.pop_back() { self.bytes -= old.values.capacity() * 4; }
            else { return; }
        }
        self.bytes += n;
        self.items.push_front(Surface { key, rect, values });
    }

    #[cfg(test)]
    pub(super) fn empty(&self) -> bool { self.items.is_empty() && self.bytes == 0 }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ordinary_8mm_reduces_both_proof_and_view_rgb_work() {
        let full=[6144,8192];
        let proof=Area{x:2976,y:3968,w:496,h:496}.expand(262,full);
        let view=Area{x:2480,y:2976,w:3*496,h:4*496}.expand(262,full);
        let old=Grid::fixed(176);
        let plan=Schedule::ordinary(full,176,proof,Some(view),287,960,64<<20);
        for a in [proof,view] {
            let input=|g:Grid|g.cells(a,full).map(|r|r.expand(287,full).len()).sum::<usize>();
            assert!(input(plan.log)*2<input(old));
            assert!(plan.log.cells(a,full).count()*2<old.cells(a,full).count());
        }
    }

    #[test]
    fn compact_prefix_bounds_ordinary_physical_and_box_jobs_across_pans() {
        let full=[6143,8191];
        let frame=Area{x:0,y:0,w:full[0],h:full[1]};
        let proof=Area{x:2861,y:3705,w:803,h:787};
        let view=proof.expand(777,full);
        let side=COMPACT_SIDE;
        let fits=|a:Area|a.w<=side && a.h<=side;
        for halo in [0,7,39,129] {
            let step=(side-2*(halo+80)).min(PATCH)/4*4;
            let plan=Schedule::plan(full,step,proof,Some(view),Some(386),halo,0,side);
            assert_eq!(plan.log_bytes+plan.box_bytes+plan.row_bytes,BOX_CACHE);
            for cell in plan.log.cells(frame,full) {
                assert!(fits(cell.expand(76,full).aligned(full,4).expand(halo,full)));
            }
            for cell in plan.boxes.cells(frame.quarter(),full.map(|v|v.div_ceil(4))) {
                assert!(cell.w*4+2*halo<=side && cell.h*4+2*halo<=side);
            }
        }
        for front in [114,248,287,309] {
            let step=(side-2*front).min(PATCH)/4*4;
            let plan=Schedule::ordinary(full,step,proof,Some(view),front,side,7<<20);
            assert!(plan.log.cells(frame,full).all(|cell|fits(cell.expand(front,full))));
        }
    }

    #[test]
    fn widening_keeps_absolute_phase_and_cost_guards_on_both_axes() {
        let full=[6125,8191];
        for (radius,side) in [(70,960),(133,860),(263,752),(287,960),(350,960)] {
            let step=((SIDE-2*radius)/4*4).min(PATCH);
            for (x,y) in [(0,0),(511,127),(3057,3928),(5441,8046)] {
                let proof=Area{x,y,w:1007.min(full[0]-x),h:1009.min(full[1]-y)};
                let view=proof.expand(850,full);
                let reference=Grid::fixed(step);
                let plan=Schedule::ordinary(full,step,proof,Some(view),radius,side,48<<20);
                for a in [proof,view] {
                    for axis in 0..2 {
                        let [n,_,work]=plan.log.cost(a,axis,full,radius);
                        let [n0,_,max]=reference.cost(a,axis,full,radius);
                        assert!(n<=n0 && work<=max);
                    }
                    let mut count=0;
                    for c in plan.log.cells(a,full) {
                        let r=c.expand(radius,full);
                        assert!(r.w<=side && r.h<=side && c.x%4==0 && c.y%4==0);
                        count+=c.clip(a).len();
                    }
                    assert_eq!(count,a.len());
                }
            }
        }
    }

    #[test]
    fn larger_box_jobs_do_not_inflate_the_center_or_full_footprint() {
        let full=[6144,8192];
        let small=full.map(|n:u32|n.div_ceil(4));
        let proof=Area{x:2976,y:3968,w:496,h:496}.expand(262,full);
        let view=Area{x:2480,y:2976,w:3*496,h:4*496}.expand(262,full);
        let plan=|mask|crate::preview_experiment::with_mask(mask,||
            Schedule::plan(full,512,proof,Some(view),Some(386),15,48<<20,SIDE));
        let old=plan(31);
        let new=plan(63);
        for target in [proof,view] {
            let box_rect=old.log.extent(target,full).quarter().expand(387,small);
            assert!(new.boxes.cells(box_rect,small).count()<old.boxes.cells(box_rect,small).count());
            for axis in 0..2 {
                let [n,e,w]=old.boxes.cost(box_rect,axis,small,4);
                let [m,f,x]=new.boxes.cost(box_rect,axis,small,4);
                assert!(m<=n && f<=e && x<=w);
            }
            for c in new.boxes.cells(box_rect,small) {
                assert!(c.w*4+30<=SIDE && c.h*4+30<=SIDE);
            }
        }
    }

    #[test]
    fn adaptive_box_grid_is_bijective_for_pans_and_repeated_cuts() {
        let full=[1537,279];
        let frame=Area{x:0,y:0,w:full[0],h:full[1]};
        let mut grid=Grid::fixed(179);
        grid.cuts=[Some([0,0,37,932,1347,1537]),Some([0,17,17,201,279,279])];
        for axis in 0..2 {
            for p in 0..full[axis] {
                let i=grid.index(p,axis);
                let lo=grid.edge(i,axis,full);
                let hi=grid.edge(i+1,axis,full);
                assert!(lo<=p && p<hi && hi-lo<=179);
            }
        }
        for area in [frame,Area{x:36,y:16,w:1214,h:188},Area{x:1536,y:278,w:1,h:1}] {
            assert_eq!(grid.cells(area,full).map(|c|c.clip(area).len()).sum::<usize>(),area.len());
        }
    }

    #[test]
    fn tightened_log_partitions_keep_pan_phase_and_shrink_first_fill() {
        let full=[6143,8191];
        let proof=Area{x:2976,y:3968,w:496,h:496}.expand(262,full);
        let view=Area{x:2480,y:2976,w:3*496,h:4*496}.expand(262,full);
        let grid=Grid::choose(512,4,full,proof,view,95);
        let tight=grid.tighten(full,proof,view,512,95);
        assert!(tight.extent(view,full).len()<grid.extent(view,full).len());
        for a in [proof,view,Area{x:0,y:0,w:full[0],h:full[1]},Area{x:2319,y:4044,w:2074,h:2327}] {
            let mut touched=0;
            for cell in tight.cells(a,full) {
                assert!(cell.w>0 && cell.h>0 && cell.w<=512 && cell.h<=512);
                assert_eq!([cell.x%4,cell.y%4],[0,0]);
                assert!(cell.end_x()==full[0] || cell.end_x()%4==0);
                assert!(cell.end_y()==full[1] || cell.end_y()%4==0);
                touched+=cell.clip(a).len();
            }
            assert_eq!(touched,a.len());
        }
        for axis in 0..2 {
            for p in 0..full[axis] {
                let id=tight.index(p,axis);
                assert!(tight.edge(id,axis,full)<=p && tight.edge(id+1,axis,full)>p);
            }
            for a in [proof,view] {
                assert!(tight.cost(a,axis,full,95).iter().zip(grid.cost(a,axis,full,95)).all(|(x,y)|*x<=y));
            }
        }
    }

    #[test]
    fn global_phase_and_odd_clipping_cover_every_requested_pixel_once() {
        for [w, h] in [[6144,8192], [2053,83], [1003,675], [511,512]] {
            let frame = Area { x: 0, y: 0, w, h };
            for (left, top) in [(0,0),(1,1),(w/2,h/2),(w-1,h-1)] {
                let proof = Area { x:left, y:top, w:(w-left).min(1018), h:(h-top).min(1020) };
                for step in [32, 196, 512] {
                    let grid=Grid::choose(step,4,[w,h],proof,frame,76);
                    for a in [frame,proof] {
                        let mut n=0;
                        let mut pixels=0;
                        for r in grid.cells(a,[w,h]) {
                            assert!(r.x%4==0 && r.y%4==0);
                            assert!(r.w>0 && r.w<=step && r.h>0 && r.h<=step);
                            assert!(r.end_x()<=w && r.end_y()<=h);
                            assert!(r.end_x()==w || r.end_x()%4==0);
                            assert!(r.end_y()==h || r.end_y()%4==0);
                            pixels+=r.clip(a).len();
                            n+=1;
                        }
                        assert_eq!(pixels,a.len());
                        assert!(n<=Grid::fixed(step).cells(a,[w,h]).count());
                    }
                }
            }
        }
    }

    #[cfg(not(feature="resource-audit"))]
    #[test]
    fn resident_quarter_grid_returns_unused_host_rows_to_log_cache() {
        let full=[6144,8192];
        let proof=Area{x:2976,y:3968,w:496,h:496}.expand(262,full);
        let view=Area{x:2480,y:2976,w:1488,h:1984}.expand(262,full);
        let plan=|radius|Schedule::plan(full,512,proof,Some(view),Some(radius),40,48<<20,SIDE);
        let prior=crate::preview_experiment::with_mask(63,||plan(265));
        let current=plan(265);
        assert_eq!(current.row_bytes,0);
        assert!(prior.row_bytes>0);
        assert_eq!(current.box_bytes,prior.box_bytes);
        assert_eq!(current.log_bytes,prior.log_bytes+prior.row_bytes);
        assert!(plan(386).row_bytes>0);
    }

    #[test]
    fn portrait_proof_spends_four_full_log_blocks_instead_of_nine() {
        let full=[6144,8192];
        let proof=Area{x:2976,y:3968,w:496,h:496}.expand(262,full);
        let view=Area{x:2480,y:2976,w:3*496,h:4*496}.expand(262,full);
        let old=Grid::fixed(512);
        assert_eq!(old.cells(proof,full).count(),9);
        let limit=48<<20;
        let plan=Schedule::plan(full,512,proof,Some(view),Some(386),40,limit,SIDE);
        assert_eq!(plan.log.cells(proof,full).count(),4);
        assert!(plan.log.cells(view,full).count()<=old.cells(view,full).count());
        let reduced=full.map(|v|v.div_ceil(4));
        let b=plan.log.extent(proof,full);
        let needed=Area{x:b.x/4,y:b.y/4,w:b.w/4,h:b.h/4}.expand(387,reduced);
        assert!(plan.boxes.extent(needed,reduced).len()<=Grid::fixed(128).extent(needed,reduced).len());
        assert!(plan.box_bytes>=plan.boxes.extent(needed,reduced).len()*12);
        assert!(plan.row_bytes>0);
        assert_eq!(plan.log_bytes+plan.box_bytes+plan.row_bytes,BOX_CACHE+limit);
    }

    #[test]
    fn phase_never_increases_proof_or_union_count_or_pixel_cost_across_formats() {
        let full=[6144,8192];
        for step in [32,68,164,316,508,512] {
            let old=Grid::fixed(step);
            for left in [0,1,527,2100,3000,5849] {
                for top in [0,11,3600,8123] {
                    let proof=Area{x:left,y:top,w:(6144-left).min(1022),h:(8192-top).min(1022)};
                    let view=proof.expand(870,full);
                    for radius in [0,386,870,2048] {
                        for limit in [0,8<<20,48<<20] {
                            let plan=Schedule::plan(full,step,proof,Some(view),Some(radius),38,limit,SIDE);
                            assert_eq!(plan.log_bytes+plan.box_bytes+plan.row_bytes,BOX_CACHE+limit);
                            assert!(plan.box_bytes>=BOX_CACHE && plan.box_bytes<=36<<20);
                            assert!(plan.row_bytes<=4<<20);
                            for a in [proof,view] {
                                assert!(plan.log.extent(a,full).len()<=old.extent(a,full).len());
                                let count=|s:Grid|s.axes(a).into_iter().map(|v|v.count()).product::<usize>();
                                assert!(count(plan.log)<=count(old));
                            }
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn horizontal_rows_match_only_the_same_absolute_columns_and_kernel() {
        let r=Area{x:11,y:31,w:130,h:902};
        let mut rows=Rows::default();
        let key=[3,1,100];
        let v=(0..r.len()).map(|x|x as f32).collect::<Vec<_>>();
        rows.save(key,r,v.clone(),MIB as usize);
        let mut out=vec![0.;r.len()];
        let next=Area{y:r.y+128,..r};
        assert_eq!(rows.read(key,next,&mut out),(159,933));
        assert_eq!(out[..774*130],v[128*130..]);
        for (bad,rect) in [([2,1,100],next),([3,0,100],next),([3,1,101],next),
                            (key,Area{x:12,..next}), (key,Area{w:129,..next})] {
            assert_eq!(rows.read(bad,rect,&mut out),(159,159));
        }
        rows.save(key,next,out,0);
        assert_eq!(rows.bytes,r.len()*4);
        rows.save(key,next,v,MIB as usize);
        assert_eq!(rows.items.len(),1);
    }
}
