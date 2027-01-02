//! Split only expensive previews. FilmLog is the same f32 boundary used by
//! export. No independently metered crops, local RNG origins or smaller PSFs.
//! A prefix scope ends before a suffix scope can own any GPU scratch.
use std::collections::VecDeque;
use spektrafilm_core::pipeline::{DiffusionScatteredFields, Pipeline, TileContext, TileCore};
use spektrafilm_gpu::{CheckedPreviewFields, PreviewCameraField, PreviewOutput, wgpu_backend::WgpuBackend};

mod schedule;
mod settled;
use schedule::{Grid, Rows, Schedule};

const MIB: u64 = 1 << 20;
pub(crate) const WORK_BYTES: u64 = 224 * MIB;
const SIDE: u32 = 752;
const PATCH: u32 = 512;
const BOX_CACHE: usize = 16 << 20;
const _: () = assert!(SIDE as u64 * SIDE as u64 * (crate::adreno::BAND_BYTES_PER_PIXEL + 60)
    + 44 * MIB <= WORK_BYTES);

// An original session may retain completed FilmLog blocks across calls.
// Cache storage is paid on top of both passes, not borrowed from display.
const LOG_WORKSPACE: u64 = (96 + 12) * MIB + WORK_BYTES;
fn cache_bytes(budget: u32, fields:u64) -> u64 {
    // Expanding the execution envelope must never evict an admissible
    // viewport by growing its optional cache faster than the available RAM.
    (u64::from(budget)*MIB).saturating_sub(LOG_WORKSPACE)
        .saturating_sub(fields).min(48*MIB)
}

const WIDE_SIDE:u32=960;
const PREFIX_BPP:u64=crate::adreno::BAND_BYTES_PER_PIXEL+60;
// Two original diffusion fields can leave less than LOG_WORKSPACE. Keep
// all fixed allocations (including the full box LRU) and reduce only the
// maximum expanded RGB dispatch. HD and previously admitted grids keep SIDE.
const COMPACT_SIDE:u32=704;
const COMPACT_WORKSPACE:u64=(96+12+44)*MIB + COMPACT_SIDE as u64*COMPACT_SIDE as u64*PREFIX_BPP;
fn prefix_side(budget:u32,fields:u64)->u32 {
    if budget>0 && crate::preview_experiment::v18()
        && u64::from(budget)*MIB<LOG_WORKSPACE.saturating_add(fields)
    {COMPACT_SIDE} else {SIDE}
}

const _: () = assert!(WIDE_SIDE as u64 * WIDE_SIDE as u64 <= crate::gpu_export::ZOOM_DISPATCH_PIXELS
    && WIDE_SIDE as u64 * WIDE_SIDE as u64 * 12 <= 12 * MIB * 9 / 10);

#[derive(Clone,Copy)]
struct Ordinary {
    side:u32,
    log_bytes:usize,
    peak:u64,
}

// Use only the slack left by this exact original session. Keep the old
// allowance for all non-pixel work, do not release or borrow optical fields.
// The ordinary route has no box LRU: its otherwise idle allocation may hold
// completed FilmLog cores only if also covered during the enlarged prefix.
fn ordinary_budget(budget:u32,fields:u64)->Ordinary {
    let limit=cache_bytes(budget,fields);
    let cap=u64::from(budget)*MIB;
    let fixed=((96+12+44)*MIB).saturating_add(fields).saturating_add(limit);
    let side=if prefix_side(budget,fields)==COMPACT_SIDE {u64::from(COMPACT_SIDE)} else {
        (cap.saturating_sub(fixed)/PREFIX_BPP).isqrt().clamp(u64::from(SIDE),u64::from(WIDE_SIDE))
    };
    let used=fixed.saturating_add(side*side*PREFIX_BPP);
    let extra=cap.saturating_sub(used).min(BOX_CACHE as u64);
    Ordinary{side:side as u32,log_bytes:(limit+extra) as usize,peak:used+extra}
}

fn layout(pipe:&Pipeline,full:[u32;2],side:u32)->Option<(bool,u32,u32,u32)> {
    if full.contains(&0) || pipe.donor_grain.is_some() || pipe.params.gpu_render_mode.is_reference()
        || pipe.gpu_diffusion_plans(full[0],full[1]).1.is_some() { return None; }
    let pitch=pipe.params.camera.pixel_size_um_override.unwrap_or_else(||
        pipe.params.camera.film_format_mm*1000./full[0].max(full[1]) as f32);
    let (front,_)=pipe.gpu_preview_split_halos(pitch);
    let physical=front>240 && pipe.gpu_physical_components(full[0],full[1]).is_some();
    let scatter_halo=if physical {pipe.gpu_scattered_raw_halo(full[0],full[1])} else {0};
    let margin=if physical {scatter_halo.checked_add(80)?} else {front};
    let step=side.checked_sub(margin.checked_mul(2)?)?.min(PATCH)/4*4;
    if step<32 {return None;}
    Some((physical,step,front,scatter_halo))
}

pub(crate) fn supported(pipe:&Pipeline, full:[u32;2])->bool {
    layout(pipe,full,SIDE).is_some()
}

pub(crate) fn original_plan(pipe: &Pipeline, full: [u32; 2], budget_mib: u32, binding: u64,
    fields: u64) -> Option<crate::gpu_export::TilePlan> {
    let [w,h] = full;
    if binding < 12*MIB { return None; }
    let side=prefix_side(budget_mib,fields);
    let (physical,_,_,_)=layout(pipe,full,side)?;
    let pitch = pipe.params.camera.pixel_size_um_override?;
    let (_,suffix) = pipe.gpu_preview_split_halos(pitch);
    let reserved = fields.checked_add(cache_bytes(budget_mib,fields))?;
    // One assembled log input up to 1 MP. Device scratch, scanner and
    // readback in the suffix are still charged by original_tile_plan.
    let workspace=if side==COMPACT_SIDE {COMPACT_WORKSPACE} else {LOG_WORKSPACE};
    let mut peak = workspace.checked_add(reserved)?;
    if !physical && crate::preview_experiment::v18() {
        peak=peak.max(ordinary_budget(budget_mib,fields).peak);
    }
    if peak > u64::from(budget_mib)*MIB { return None; }
    let mut plan = crate::gpu_export::original_tile_plan(w,h,suffix,budget_mib,binding,reserved+BOX_CACHE as u64).ok()?;
    plan.estimated_bytes = plan.estimated_bytes.max(peak);
    Some(plan)
}

#[derive(Debug,Clone,Copy,PartialEq,Eq)]
struct Area { x:u32, y:u32, w:u32, h:u32 }

impl Area {
    fn end_x(self)->u32 { self.x+self.w }
    fn end_y(self)->u32 { self.y+self.h }
    fn len(self)->usize { self.w as usize*self.h as usize }
    fn expand(self, r:u32, [w,h]:[u32;2])->Self {
        let x=self.x.saturating_sub(r);
        let y=self.y.saturating_sub(r);
        Self { x,y, w:self.end_x().saturating_add(r).min(w)-x, h:self.end_y().saturating_add(r).min(h)-y }
    }
    fn tile(self,[full_width,full_height]:[u32;2])->TileContext {
        TileContext { full_width,full_height,x:self.x,y:self.y }
    }
    fn index(self,x:u32,y:u32)->usize { ((y-self.y)*self.w+x-self.x) as usize }
    fn clip(self, b:Self)->Self {
        let x=self.x.max(b.x);
        let y=self.y.max(b.y);
        Self { x,y,w:self.end_x().min(b.end_x()).saturating_sub(x),
            h:self.end_y().min(b.end_y()).saturating_sub(y) }
    }
    fn aligned(self, [w,h]:[u32;2], factor:u32)->Self {
        let x=self.x/factor*factor;
        let y=self.y/factor*factor;
        Self {x,y,w:(self.end_x().div_ceil(factor)*factor).min(w)-x,
            h:(self.end_y().div_ceil(factor)*factor).min(h)-y}
    }
    fn rect(self)->[u32;4] { [self.x,self.y,self.w,self.h] }

    fn quarter(self)->Self {
        let x=self.x/4;
        let y=self.y/4;
        Self{x,y,w:self.end_x().div_ceil(4)-x,h:self.end_y().div_ceil(4)-y}
    }

    /// Join adjacent full 4×4 box cells only outside the already decoded
    /// center. Reuse the exact input extent charged by the selected plan.
    fn joined_boxes(self, next:Self, full:[u32;2], source:Self, halo:u32, side:u32)->Option<Self> {
        let row=self.end_x()==next.x && self.y==next.y && self.h==next.h;
        let col=self.end_y()==next.y && self.x==next.x && self.w==next.w;
        if !row && !col {return None;}
        let joined = Self{x:self.x*4,y:self.y*4,
            w:(next.end_x()*4).min(full[0])-self.x*4,
            h:(next.end_y()*4).min(full[1])-self.y*4};
        let expanded=joined.expand(halo,full);
        (joined.clip(source).len()==0 && expanded.w<=side && expanded.h<=side
            && expanded.len()<=1024*1024).then_some(joined)
    }

    // Both inputs are absolute 4x-aligned apart from a real image edge.
    // Only trim a whole strip: the remainder must still be a single GPU
    // scatter job. Never trade a tiny overlap for multiple extra submissions.
    fn shared_strip(self, source:Self)->Option<(Self,Self)> {
        self.edge_strip(source,4)
    }
    fn edge_strip(self,source:Self,min_fraction:u32)->Option<(Self,Self)> {
        let a=self.clip(source);
        if a==self || a.len()*(min_fraction as usize)<self.len() {return None;}
        let rest=if a.w==self.w && a.y==self.y {
            Self{y:a.end_y(),h:self.h-a.h,..self}
        } else if a.w==self.w && a.end_y()==self.end_y() {
            Self{h:self.h-a.h,..self}
        } else if a.h==self.h && a.x==self.x {
            Self{x:a.end_x(),w:self.w-a.w,..self}
        } else if a.h==self.h && a.end_x()==self.end_x() {
            Self{w:self.w-a.w,..self}
        } else {return None};
        // Only a physical right/bottom frame edge can cut a 4x4 group.
        (a.quarter().len()+rest.quarter().len()==self.quarter().len()).then_some((a,rest))
    }
}

// Raw contributes the untouched center plus full/half-grid kernels.
// Quarter-grid components get their own exact, absolutely aligned boxes.
fn supports(components:&[spektrafilm_gpu::HalationComponentGpu])->Option<(u32,Option<u32>)> {
    let mut raw=0;
    let mut widest=None;
    for s in components.iter().flat_map(|v|v.sigma_px) {
        let d=spektrafilm_gpu::optical_blur_factor(s);
        let r=spektrafilm_gpu::back_reflection_fir_radius(s/d as f32)?;
        match d {
            1=>raw=raw.max(r),
            2=>raw=raw.max((r+2)*d),
            4=>widest=Some(r.max(widest.unwrap_or(0))),
            _=>return None,
        }
    }
    Some((raw,widest))
}

fn zeros(len:usize)->Option<Vec<f32>> {
    let mut v=Vec::new();
    v.try_reserve_exact(len).ok()?;
    v.resize(len,0.);
    Some(v)
}

fn copy_rgb(input:&[f32], from:Area, output:&mut [f32], dest:Area) {
    let r=from.clip(dest);
    for y in r.y..r.end_y() {
        let i=from.index(r.x,y)*3;
        let j=dest.index(r.x,y)*3;
        output[j..j+r.w as usize*3].copy_from_slice(&input[i..i+r.w as usize*3]);
    }
}

// Physical neighbours overlap twice the true raw halo. Unlike the
// quarter-grid path no box conversion is needed for retained pixels.
// Always issue at most one new scatter. Drop the prior payload before
// launching that job: raw + input + compact output fit the same 3 RGB
// host tiles as a box miss in finish_raw (within the +60 B/px charge).
fn scatter_next(area:Area, prior:Option<(Area,Vec<f32>)>,
    scatter:impl FnOnce(Area)->Option<Vec<f32>>)->Option<Vec<f32>>
{
    if let Some((old,pixels))=prior {
        let overlap=area.clip(old);
        if overlap==area {
            let mut raw=zeros(area.len()*3)?;
            copy_rgb(&pixels,old,&mut raw,area);
            return Some(raw);
        }
        if let Some((_,rest))=area.edge_strip(old,12) {
            let mut raw=zeros(area.len()*3)?;
            copy_rgb(&pixels,old,&mut raw,area);
            drop(pixels);
            let suffix=scatter(rest)?;
            copy_rgb(&suffix,rest,&mut raw,area);
            return Some(raw);
        }
    }
    scatter(area)
}

#[derive(Default)]
struct Blocks {
    items: VecDeque<(Area,Vec<f32>)>,
    bytes: usize,
    evictions: u64,
}

impl Blocks {
    fn get(&mut self, area:Area)->Option<&[f32]> {
        let pos=self.items.iter().position(|(r,_)| *r==area)?;
        let hit=self.items.remove(pos)?;
        self.items.push_front(hit);
        Some(&self.items.front()?.1)
    }

    fn collect_misses(&mut self, cells:impl Iterator<Item=Area>, check:&mut dyn FnMut()->bool,
        mut copy:impl FnMut(Area,&[f32]))->Option<Vec<Area>> {
        let mut pending=Vec::new();
        for cell in cells {
            if !check() {return None;}
            if let Some(hit)=self.get(cell) {
                copy(cell,hit);
            } else {
                pending.try_reserve(1).ok()?;
                pending.push(cell);
            }
        }
        Some(pending)
    }

    fn put(&mut self, key:Area, data:Vec<f32>, limit:usize) {
        let n=data.capacity()*4;
        if n>limit {return;}
        while self.bytes+n>limit || self.items.len()>=256 {
            if let Some((_,v))=self.items.pop_back() {
                self.bytes-=v.capacity()*4;
                self.evictions=self.evictions.saturating_add(1);
            }
            else {return;}
        }
        self.bytes+=n;
        self.items.push_front((key,data));
    }
}

#[derive(Default, Debug)]
pub(crate) struct Work {
    pub(crate) film_log_blocks: u64,
    pub(crate) film_log_pixels: u64,
    pub(crate) film_log_hit_pixels: u64,
    pub(crate) scatter_pixels: u64,
    pub(crate) box_pixels: u64,
    pub(crate) reused_rows: u64,
    pub(crate) box_hit_pixels: u64,
    pub(crate) box_evictions: u64,
    pub(crate) film_log_evictions: u64,
    pub(crate) continuation_hit_pixels: u64,
    pub(crate) box_cache_bytes: u64,
    pub(crate) film_log_cache_bytes: u64,
}

// Move a checked source allocation directly to the next overlapping
// FilmLog read. The owning stage may retain the allocation in its budget.
pub(crate) type PreviousSource = Option<([u32;4], Vec<f32>)>;

/// A serial original-grid session can carry a single allocation from
/// one clipped patch to the next. The owning stage charges Vec capacity
/// independently of both execution passes. Never cross the two domains.
pub(crate) struct Continuation {
    area: Area,
    pixels: Vec<f32>,
    scattered: bool,
}

impl Continuation {
    pub(crate) fn bytes(&self) -> usize { self.pixels.capacity()*4 }

    // A pan can enter at any of four corners. Compare the two snakes and
    // their reverses, including gaps left by FilmLog hits. An RGB window
    // can grow only by discarding its contents. RAW requires one remainder.
    fn orient(&self,missing:&mut [Area],full:[u32;2],halo:u32,scatter_halo:u32) {
        if missing.len()<2 {return;}
        let cost=|cells:&[Area],reverse:bool| {
            let mut old=self.area;
            let mut capacity=self.pixels.capacity();
            let mut expanded=0usize;
            let mut fresh=0usize;
            for i in 0..cells.len() {
                let cell=cells[if reverse {cells.len()-1-i} else {i}];
                let request=cell.expand(halo,full);
                if self.scattered {
                    let r=request.aligned(full,4);
                    // Match scatter_next and Pass::scatter. A thinner strip
                    // near an interior edge may need more halo than a wider
                    // one clipped at the image boundary.
                    if r.clip(old)!=r {
                        let rest=r.edge_strip(old,12).map_or(r,|(_,rest)|rest);
                        fresh+=rest.len();
                        expanded+=rest.expand(scatter_halo,full).len();
                    }
                    old=r;
                } else {
                    fresh+=request.len();
                    if request.len()*3<=capacity {fresh-=request.clip(old).len();}
                    else {capacity=request.len()*3;}
                    old=request;
                }
            }
            (expanded,fresh)
        };
        let mirror=|cells:&mut [Area]| {
            for row in cells.chunk_by_mut(|a,b|a.y==b.y) {row.reverse();}
        };
        let forward=cost(missing,false);
        let reverse=cost(missing,true);
        mirror(missing);
        let other=cost(missing,false);
        let back=cost(missing,true);
        if forward.min(reverse)<=other.min(back) {
            mirror(missing);
            if reverse<forward {missing.reverse();}
        } else if back<other {missing.reverse();}
    }
}

fn snake(cells: &mut [Area]) {
    // Turn at the end of each row, instead of returning diagonally to
    // the opposite edge, so consecutive reads can reuse their halos.
    for (row, stripe) in cells.chunk_by_mut(|a,b|a.y==b.y).enumerate() {
        if row % 2 == 1 { stripe.reverse(); }
    }
}

pub(crate) struct Cache {
    pub(crate) work: Work,
    pub(crate) export_log: bool,
    schedule: Option<Schedule>,
    initial: Option<Area>,
    rows: Rows,
    log: Blocks,
    boxes: Blocks,
    limit: usize,
    ordinary: Option<Ordinary>,
    #[cfg(not(feature = "resource-audit"))]
    packed: Vec<f32>,
}

impl Cache {
    pub(crate) fn new(budget:u32,fields:u64)->Self {
        Self { work:Work::default(), export_log:false, schedule:None, initial:None, rows:Rows::default(),
            log:Blocks::default(), boxes:Blocks::default(), limit:cache_bytes(budget,fields) as usize,
            #[cfg(not(feature = "resource-audit"))]
            packed: Vec::new(),
            ordinary:(budget>0).then(||ordinary_budget(budget,fields)) }
    }

    pub(crate) fn set_visible(&mut self, [x,y,w,h]:[u32;4]) {
        self.initial=Some(Area{x,y,w,h});
    }

    #[cfg(test)]
    pub(crate) fn empty(&self)->bool {
        self.log.items.is_empty() && self.boxes.items.is_empty() && self.rows.empty()
    }

    pub(crate) fn clear(&mut self) {
        self.log=Blocks::default();
        self.boxes=Blocks::default();
        self.rows=Rows::default();
        #[cfg(not(feature = "resource-audit"))]
        { self.packed = Vec::new(); }
        self.work=Work::default();
    }

    // This cache is private to a single source stamp, pipeline and optical
    // field. It is never handed to a different session or a different grade.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn region(&mut self, pipe:&spektrafilm_core::pipeline::FrozenPipeline, gpu:&WgpuBackend, fields:&CheckedPreviewFields<DiffusionScatteredFields>,
        full:[u32;2], [x,y,w,h]:[u32;4], continuation:&mut Option<Continuation>, read:&mut dyn FnMut([u32;4],PreviousSource)->Option<Vec<f32>>,
        check:&mut dyn FnMut()->bool) -> Option<Vec<f32>> {
        if w==0 || h==0 || x.checked_add(w)?>full[0] || y.checked_add(h)?>full[1]
            || u64::from(w)*u64::from(h)>crate::gpu_export::ZOOM_DISPATCH_PIXELS {return None;}
        self.assemble(pipe,Some(pipe),gpu,fields,fields.camera_field(),full,Area{x,y,w,h},continuation,read,check)
    }

    #[allow(clippy::too_many_arguments)]
    fn assemble(&mut self,pipe:&Pipeline,frozen:Option<&spektrafilm_core::pipeline::FrozenPipeline>,gpu:&WgpuBackend,fields:&DiffusionScatteredFields,
        field_proof:Option<PreviewCameraField<'_>>,full:[u32;2],dest:Area,continuation:&mut Option<Continuation>,read:&mut dyn FnMut([u32;4],PreviousSource)->Option<Vec<f32>>,
        check:&mut dyn FnMut()->bool)->Option<Vec<f32>> {
        // An original session may already own its print field. Its log-only
        // prefix uses a pipeline without the enlarger, still enforced by
        // layout(); a complete HD pass must not silently skip this stage.
        let print_ready=self.initial.is_some() && crate::preview_experiment::v18();
        if !check() || (fields.enlarger.is_some() && !print_ready)
            || pipe.params.gpu_render_mode.is_reference() {return None;}
        let side=self.ordinary.map_or(SIDE,|v|v.side.min(SIDE));
        let (mut physical,mut step,front,mut scatter_halo)=layout(pipe,full,side)?;
        // A settled wide frame can sit just below the original 240 px
        // crossover. Use the physical route only inside the existing split,
        // and only when it increases usable core area.
        if (self.export_log || (self.initial.is_none() && crate::preview_experiment::hd() && front>=180))
            && !physical && pipe.gpu_physical_components(full[0],full[1]).is_some()
        {
            let halo=pipe.gpu_scattered_raw_halo(full[0],full[1]);
            let width=side.saturating_sub(halo.saturating_add(80).saturating_mul(2)).min(PATCH)/4*4;
            if width>step || (self.export_log && width>=32) {
                physical=true;
                step=width;
                scatter_halo=halo;
            }
        }
        let hd_ordinary = self.initial.is_none() && self.ordinary.is_none() && !physical;
        let v18=(self.ordinary.is_some() || hd_ordinary) && crate::preview_experiment::v18();
        let ordinary=self.ordinary.filter(|_|v18 && !physical);
        let geometry=crate::preview_experiment::geometry() && physical;
        let (raw_halo,widest)=if geometry {
            supports(&pipe.gpu_physical_components(full[0],full[1])?.0)?
        } else {(76,None)};
        let mut out=zeros(dest.len()*3)?;
        let schedule=if let Some(plan)=self.schedule {
            plan
        } else {
            let plan=if geometry {
                Schedule::plan(full,step,dest,self.initial,widest,scatter_halo,self.limit,side)
            } else if let Some(v)=ordinary {
                Schedule::ordinary(full,step,dest,self.initial,front,v.side,v.log_bytes)
            } else {
                let extra=if physical && front>1536 {self.limit.min(20 << 20)} else {0};
                Schedule{log:Grid::fixed(step),boxes:Grid::fixed((side-2*scatter_halo).min(PATCH)/4),
                    log_bytes:self.limit-extra,box_bytes:BOX_CACHE+extra,row_bytes:0}
            };
            self.schedule=Some(plan);
            plan
        };
        let prior_evictions=(self.log.evictions,self.boxes.evictions);
        self.work=Work{box_cache_bytes:schedule.box_bytes as u64,
            film_log_cache_bytes:schedule.log_bytes as u64,..Work::default()};
        let transport=crate::preview_experiment::transport();
        // Pool scalar strip buffers + immutable constants within this physical prefix.
        // Scatter and physical blocks run serially inside this scope and drop together
        // before any following suffix endpoint.
        #[cfg(not(feature="resource-audit"))]
        let _constants=(physical && transport).then(||gpu.export_physical_scope());
        #[cfg(not(feature="resource-audit"))]
        let _pool=ordinary.map(|v|v.side)
            .or_else(|| (hd_ordinary && v18).then_some(side))
            .map(|s|gpu.export_tile_scope(u64::from(s).pow(2)));
        // Original detail already owns a pitch-pinned FrozenPipeline for
        // the whole session. A standalone HD pass pins just this invocation.
        let pinned=(frozen.is_none() && !physical && v18)
            .then(||pipe.pinned_export_pipeline(full[0],full[1])).flatten();
        let session=match (pinned.as_ref(), frozen) {
            (Some(p), _) => p.export_session(),
            (None, Some(owner)) => owner.export_session(),
            _ => pipe.export_session(),
        };
        let unified=crate::preview_experiment::unified() && self.initial.is_some();
        let mut pass=Pass{share_center:unified && geometry,export_log:self.export_log,pipe,session:&session,gpu,fields,field_proof,full,read,check,boxes:&mut self.boxes,scatter_halo,
            schedule,rows:&mut self.rows,work:&mut self.work,geometry,transport,raw_halo,
            v18,side:ordinary.map_or(side,|v|v.side),full_boxes:None,previous:None,
            #[cfg(not(feature = "resource-audit"))]
            packed_scratch:std::mem::take(&mut self.packed),
            #[cfg(not(feature = "resource-audit"))]
            packed_limit:schedule.log_bytes.saturating_sub(self.log.bytes).min(12 << 20)};
        if self.initial.is_none() && self.ordinary.is_none() && geometry && transport
            && crate::preview_experiment::unified() && crate::preview_experiment::hd()
        {
            pass.v18=true;
            if pass.settled(step,widest.is_some(),&mut out)? { return Some(out); }
        }
        let mut cells=schedule.log.cells(dest,full);
        // A miss near the top-left can evict a later hit in the same
        // request. Copy all existing intersections before admitting misses.
        // On an empty cache (always true for HD) keep a single streaming pass.
        let roll_raw=geometry && transport && unified;
        let mut previous_raw=None;
        let rolling=roll_raw || (ordinary.is_some() && unified);
        let pin=rolling || ((geometry || ordinary.is_some()) && !self.log.items.is_empty());
        let mut missing=if pin {
            self.log.collect_misses(&mut cells,pass.check,|cell,hit|{
                copy_rgb(hit,cell,&mut out,dest);
                pass.work.film_log_hit_pixels+=cell.clip(dest).len() as u64;
            })?
        } else {Vec::new()};
        if rolling {
            snake(&mut missing);
            if let Some(prior)=continuation.take().filter(|v|v.scattered==roll_raw) {
                prior.orient(&mut missing,full,if roll_raw {raw_halo} else {front},scatter_halo);
                if roll_raw { previous_raw=Some((prior.area,prior.pixels)); }
                else { pass.previous=Some((prior.area.rect(),prior.pixels)); }
            }
        }
        for cell in missing.into_iter().chain(cells) {
            if !(pass.check)() {return None;}
            if !pin && let Some(hit)=self.log.get(cell) {
                copy_rgb(hit,cell,&mut out,dest);
                pass.work.film_log_hit_pixels+=cell.clip(dest).len() as u64;
                continue;
            }
            let pixels=if physical {pass.physical(cell,roll_raw,&mut previous_raw)?} else {pass.log_core(cell,front)?};
            if pixels.len()!=cell.len()*3 || !spektrafilm_gpu::finite_f32(&pixels) || !(pass.check)() {return None;}
            copy_rgb(&pixels,cell,&mut out,dest);
            pass.work.film_log_blocks+=1;
            pass.work.film_log_pixels+=cell.len() as u64;
            if schedule.log_bytes!=0 {
                // A completed photographic block always wins over idle
                // workspace. Neither can borrow the other's budget twice.
                #[cfg(not(feature = "resource-audit"))]
                if self.log.bytes + pixels.capacity()*4 + pass.packed_scratch.capacity()*4 > schedule.log_bytes {
                    pass.packed_scratch = Vec::new();
                }
                self.log.put(cell,pixels,schedule.log_bytes);
                #[cfg(not(feature = "resource-audit"))]
                { pass.packed_limit=schedule.log_bytes.saturating_sub(self.log.bytes).min(12 << 20); }
            }
        }
        #[cfg(not(feature = "resource-audit"))]
        if pass.packed_scratch.capacity()*4 <= pass.packed_limit {
            self.packed = pass.packed_scratch;
        }
        if rolling {
            *continuation=if roll_raw {
                previous_raw.map(|(area,pixels)|Continuation{area,pixels,scattered:true})
            } else {
                pass.previous.map(|([x,y,w,h],pixels)|Continuation{area:Area{x,y,w,h},pixels,scattered:false})
            };
        }
        pass.work.film_log_evictions=self.log.evictions.saturating_sub(prior_evictions.0);
        pass.work.box_evictions=pass.boxes.evictions.saturating_sub(prior_evictions.1);
        Some(out)
    }
}

pub(crate) fn film_log(pipe:&Pipeline,gpu:&WgpuBackend,fields:&DiffusionScatteredFields,
    full:[u32;2],input:&[f32],check:&mut dyn FnMut()->bool)->Option<Vec<f32>> {
    let [w,h]=full;
    if w==0 || h==0 || w.max(h)>3072 || gpu.max_storage_buffer_binding_size()<12*MIB
        || input.len()!=w as usize*h as usize*3 {return None;}
    let frame=Area{x:0,y:0,w,h};
    let mut cache=Cache::new(0,0);
    let checked=if crate::preview_experiment::transport() {
        fields.camera.as_ref().filter(|cam|cam.disk.is_none()).and_then(|cam|PreviewCameraField::new(&cam.field))
    } else {None};
    cache.assemble(pipe,None,gpu,fields,checked,full,frame,&mut None,&mut |[x,y,w,h],prior|{
        let r=Area{x,y,w,h};
        let need=r.len()*3;
        let mut pixels=if let Some((_,mut buf))=prior {
            if buf.capacity()>=need {
                buf.clear();
                buf.resize(need,0.0);
                buf
            } else {
                drop(buf);
                zeros(need)?
            }
        } else {
            zeros(need)?
        };
        copy_rgb(input,frame,&mut pixels,r);
        Some(pixels)
    },check)
}

struct Pass<'a> {
    export_log:bool,
    pipe:&'a Pipeline,
    session:&'a spektrafilm_core::pipeline::ExportSession<'a>,
    gpu:&'a WgpuBackend,
    fields:&'a DiffusionScatteredFields,
    full:[u32;2],
    read:&'a mut dyn FnMut([u32;4],PreviousSource)->Option<Vec<f32>>,
    check:&'a mut dyn FnMut()->bool,
    boxes:&'a mut Blocks,
    field_proof:Option<PreviewCameraField<'a>>,
    rows:&'a mut Rows,
    work:&'a mut Work,
    schedule:Schedule,
    geometry:bool,
    transport:bool,
    scatter_halo:u32,
    raw_halo:u32,
    v18:bool,
    side:u32,
    full_boxes:Option<Vec<f32>>,
    share_center:bool,
    previous:PreviousSource,
    #[cfg(not(feature = "resource-audit"))]
    packed_scratch:Vec<f32>,
    #[cfg(not(feature = "resource-audit"))]
    packed_limit:usize,
}

impl Pass<'_> {
    fn input(&mut self,r:Area)->Option<Vec<f32>> {
        if r.w>self.side || r.h>self.side || !(self.check)() {return None;}
        // Avoid a realloc peak when a clipped source grows into a full tile.
        let prior=self.previous.take().filter(|(_,v)| v.capacity()>=r.len()*3);
        if let Some(([x,y,w,h],_))=&prior {
            self.work.continuation_hit_pixels+=r.clip(Area{x:*x,y:*y,w:*w,h:*h}).len() as u64;
        }
        let v=(self.read)(r.rect(),prior)?;
        (v.len()==r.len()*3 && (self.check)()).then_some(v)
    }

    fn log_core(&mut self,cell:Area,radius:u32)->Option<Vec<f32>> {
        let r=cell.expand(radius,self.full);
        let input=self.input(r)?;
        let crop=TileCore{x:cell.x-r.x,y:cell.y-r.y,width:cell.w,height:cell.h};
        if self.v18 {
            let input=spektrafilm_gpu::ExportInput::from(input);
            // The export endpoint has no PreviewInput allocation proof.
            // Validate only its exact bilinear footprint when it is small
            // enough for host, upload and device storage together.
            #[cfg(feature="precision-f64")]
            let window=crate::detail::camera_window(self.fields,self.full,r.rect())?;
            #[cfg(feature="precision-f64")]
            let fields=window.as_ref().unwrap_or(self.fields);
            #[cfg(not(feature="precision-f64"))]
            let fields=self.fields;
            let log=self.session.render(&input,r.w,r.h,r.tile(self.full),crop,
                self.gpu,Some(fields),spektrafilm_gpu::ChainStart::Rgb,
                spektrafilm_gpu::ChainStop::FilmLog,None,self.check)?;
            if crate::preview_experiment::unified() {self.previous=Some((r.rect(),input.into_pixels()));}
            return Some(log.data);
        }
        let log=self.pipe.tap_export_log_core(&input,r.w,r.h,r.tile(self.full),crop,
            self.gpu,Some(self.fields),&mut *self.check)?;
        Some(log.data.into_iter().map(|v|v as f32).collect())
    }

    /// ScatteredRaw already includes global metering, headroom, diffusion,
    /// lens and scatter. The directional PSF must start here, not from RGB.
    fn scatter(&mut self,cell:Area,boxes:bool)->Option<Vec<f32>> {
        #[cfg(not(feature = "resource-audit"))]
        {
            // Reuse the packing arena only in unused log-cache bytes.
            if self.packed_scratch.capacity()*4 > self.packed_limit {
                self.packed_scratch = Vec::new();
            }
        }
        let r=cell.expand(self.scatter_halo,self.full);
        let input=self.input(r)?;
        self.work.scatter_pixels+=r.len() as u64;
        if self.transport {
            let n=if boxes {cell.w.div_ceil(4) as usize*cell.h.div_ceil(4) as usize} else {cell.len()};
            let mut data=zeros(n*3)?;
            let mut tile=if boxes {
                PreviewOutput::for_scatter_boxes(&input,self.full,r.rect(),cell.rect(),&mut data)?
            } else {
                PreviewOutput::for_region(&input,self.full,r.rect(),cell.rect(),&mut data)?
            };
            if let Some(proof)=self.field_proof {tile.set_camera_field(proof);}
            self.session.preview_spatial_into(&mut tile,self.gpu,Some(self.fields),false,&mut *self.check)?;
            return Some(data);
        }
        debug_assert!(!boxes);
        let image=self.pipe.process_gpu_spatial_endpoint_controlled(&input,r.w,r.h,
            r.tile(self.full),self.gpu,Some(self.fields),false,&mut *self.check)?;
        let mut data=zeros(cell.len()*3)?;
        for y in cell.y..cell.end_y() {
            let i=r.index(cell.x,y)*3;
            let j=cell.index(cell.x,y)*3;
            for (dst,&v) in data[j..j+cell.w as usize*3].iter_mut().zip(&image.data[i..]) {
                *dst=v as f32;
            }
        }
        Some(data)
    }

    /// Share a box reduction between all wide components. The origin is an
    /// integer multiple of four in the source, including at clipped edges.
    fn box_strip(&mut self, area:Area, channel:usize, dst:&mut[f32], raw:&[f32], source:Area)->Option<()> {
        let size=self.full.map(|v|v.div_ceil(4));
        if let Some(rgb)=&self.full_boxes {
            for y in area.y..area.end_y() {
                let src=((y*size[0]+area.x)*3) as usize;
                let i=area.index(area.x,y);
                for (v,pixel) in dst[i..i+area.w as usize].iter_mut().zip(rgb[src..].chunks_exact(3)) {
                    *v=pixel[channel];
                }
            }
            return Some(());
        }
        let mut cells=self.schedule.boxes.cells(area,size);
        let mut copy=|b:Area,rgb:&[f32]|{
            let r=b.clip(area);
            for y in r.y..r.end_y() {
                for x in r.x..r.end_x() {dst[area.index(x,y)]=rgb[b.index(x,y)*3+channel];}
            }
        };
        let pin=self.geometry && !self.boxes.items.is_empty();
        let missing=if pin {
            self.boxes.collect_misses(&mut cells,self.check,|b,hit|{
                self.work.box_hit_pixels+=b.clip(area).len() as u64;
                copy(b,hit);
            })?
        } else {Vec::new()};
        let mut todo = missing.into_iter().chain(cells).peekable();
        while let Some(b) = todo.next() {
            if !(self.check)() {return None;}
            if pin || self.boxes.get(b).is_none() {
                if self.transport && self.geometry {
                    if let Some(next) = todo.peek().copied() {
                        if (self.share_center || b.y==next.y)
                            && let Some(joined) = b.joined_boxes(next,self.full,source,self.scatter_halo,self.side) {
                            let data = self.scatter(joined,true)?;
                            todo.next();
                            for cell in [b,next] {
                                if !(self.check)() {return None;}
                                let mut rgb = zeros(cell.len()*3)?;
                                copy_rgb(&data,joined.quarter(),&mut rgb,cell);
                                copy(cell,&rgb);
                                self.work.box_pixels+=cell.len() as u64;
                                self.boxes.put(cell,rgb,self.schedule.box_bytes);
                            }
                            continue;
                        }
                    }
                }
                let cell=Area { x:b.x*4, y:b.y*4, w:(b.w*4).min(self.full[0]-b.x*4),
                    h:(b.h*4).min(self.full[1]-b.y*4) };
                // The center already has full-resolution ScatteredRaw. Reuse
                // it on completely covered boxes (including partial true edges).
                let local=cell.clip(source)==cell;
                // A partial true edge still has the same absolute 4x4 phase
                // and f32 reduction order as preview_scatter_boxes. Reuse
                // only a full strip so the rest needs at most one dispatch.
                let shared=if (self.v18 || self.share_center) && self.transport && !local {
                    cell.shared_strip(source)
                } else {None};
                let data=if let Some((fragment,rest))=shared {
                    let mut data=zeros(b.len()*3)?;
                    let partial=self.scatter(rest,true)?;
                    copy_rgb(&partial,rest.quarter(),&mut data,b);
                    let q=fragment.quarter();
                    for y in q.y..q.end_y() {
                        if !(self.check)() {return None;}
                        for x in q.x..q.end_x() {
                            let dest=b.index(x,y)*3;
                            for c in 0..3 {data[dest+c]=reduce(raw,source,x,y,4,c);}
                        }
                    }
                    data
                } else if self.transport && !local {
                    self.scatter(cell,true)?
                } else {
                    let other;
                    let (pixels,origin)=if local {
                        (raw,source)
                    } else {
                        other=self.scatter(cell,false)?;
                        (other.as_slice(),cell)
                    };
                    let mut data=zeros(b.len()*3)?;
                    for y in b.y..b.end_y() {
                        for x in b.x..b.end_x() {
                            let dest=b.index(x,y)*3;
                            for c in 0..3 {data[dest+c]=reduce(pixels,origin,x,y,4,c);}
                        }
                    }
                    data
                };
                if !(self.check)() {return None;}
                self.work.box_pixels+=b.len() as u64;
                self.boxes.put(b,data,self.schedule.box_bytes);
            }
            copy(b,self.boxes.get(b)?);
        }
        Some(())
    }

    /// Each job has a halo on one axis only. Keep all taps up to the
    /// image boundary. The intermediate only holds the columns consumed
    /// by the vertical pass and each pass has its own cancellation fences.
    #[allow(clippy::too_many_arguments)]
    fn component(&mut self, cell:Area, raw:&[f32], source:Area, channel:usize,
        k:usize, sigma:f32, weight:f32, sums:&mut [f32], filters:&mut [Option<Interpolation>;2])->Option<()> {
        let d=spektrafilm_gpu::optical_blur_factor(sigma);
        let reduced=sigma/d as f32;
        let radius=spektrafilm_gpu::back_reflection_fir_radius(reduced)?;
        let size=self.full.map(|v|v.div_ceil(d));
        let direct=self.geometry && d==1;
        let dim=|start:u32,end:u32,n:u32|{
            if direct {return (start,end-start);}
            let a=sample_axis(start,n,d).0;
            (a,sample_axis(end-1,n,d).1+1-a)
        };
        let (x,w)=dim(cell.x,cell.end_x(),size[0]);
        let (y,h)=dim(cell.y,cell.end_y(),size[1]);
        let target=Area{x,y,w,h};
        let area=target.expand(radius,size);
        let mid=Area{x,w,..area};
        // Explicitly cap host scratch even on synthetic super-resolution
        // grids. GPU work per submission is capped independently.
        if mid.len()>1024*1024 || area.w==0 {return None;}
        let plane=|pass:&mut Self,strip:Area|->Option<Vec<f32>> {
            let mut plane=zeros(strip.len())?;
            if d==4 {
                pass.box_strip(strip,channel,&mut plane,raw,source)?;
            } else {
                if strip.x*d<source.x || strip.y*d<source.y
                    || (strip.end_x()*d).min(pass.full[0])>source.end_x()
                    || (strip.end_y()*d).min(pass.full[1])>source.end_y() { return None; }
                if pass.v18 && d==1 {
                    for y in strip.y..strip.end_y() {
                        let src=source.index(strip.x,y)*3;
                        let out=strip.index(strip.x,y);
                        for (p,rgb) in plane[out..out+strip.w as usize].iter_mut()
                            .zip(raw[src..].chunks_exact(3)) {
                            *p=0.0+rgb[channel];
                        }
                    }
                } else {
                    for yy in strip.y..strip.end_y() {
                        for xx in strip.x..strip.end_x() {
                            plane[strip.index(xx,yy)]=reduce(raw,source,xx,yy,d,channel);
                        }
                    }
                }
            }
            Some(plane)
        };
        let term=if WgpuBackend::preview_pair_fits([area.w,area.h],[w,h],radius)
            || (self.transport && WgpuBackend::preview_resident_pair_fits([area.w,area.h],[w,h],radius))
        {
            let input=plane(self,area)?;
            self.gpu.preview_physical_pair(&input,[area.w,area.h],[x-area.x,y-area.y,w,h],
                reduced,self.check,[k as u32,channel as u32])?
        } else {
            let mut horizontal=zeros(mid.len())?;
            // Keep all read halos. Only the target columns go into the
            // vertical pass, and only its target rows reach interpolation.
            let rows=WgpuBackend::preview_halation_axis_lines(area.w,w,radius)?.min(512);
            let cols=WgpuBackend::preview_halation_axis_lines(area.h,h,radius)?;
            let context=Some((k as u32,channel as u32));
            let key=[k as u32,channel as u32,sigma.to_bits()];
            let cache_rows=d==4 && self.schedule.row_bytes!=0;
            let (lo,hi)=if cache_rows {
                self.rows.read(key,mid,&mut horizontal)
            } else {(area.y,area.y)};
            self.work.reused_rows+=u64::from(hi-lo);
            for (start,end) in [(area.y,lo),(hi,area.end_y())] {
                for y in (start..end).step_by(rows as usize) {
                    if !(self.check)() {return None;}
                    let strip=Area{y,h:rows.min(end-y),..area};
                    let plane=plane(self,strip)?;
                    let filtered=self.gpu.preview_physical_blur_axis(&plane,strip.w,strip.h,
                        reduced,true,[x-strip.x,w],32*MIB,self.check,context)?;
                    let dest=mid.index(x,y);
                    horizontal[dest..dest+(w*strip.h) as usize].copy_from_slice(&filtered);
                }
            }
            let mut term=zeros(target.len())?;
            for x in (target.x..target.end_x()).step_by(cols as usize) {
                if !(self.check)() {return None;}
                let strip=Area{x,w:cols.min(target.end_x()-x),..mid};
                let mut plane=zeros(strip.len())?;
                for yy in strip.y..strip.end_y() {
                    let src=mid.index(x,yy);
                    let dst=strip.index(x,yy);
                    plane[dst..dst+strip.w as usize].copy_from_slice(&horizontal[src..src+strip.w as usize]);
                }
                let filtered=self.gpu.preview_physical_blur_axis(&plane,strip.w,strip.h,
                    reduced,false,[target.y-strip.y,h],32*MIB,self.check,context)?;
                for yy in target.y..target.end_y() {
                    let src=((yy-target.y)*strip.w) as usize;
                    let dst=target.index(x,yy);
                    term[dst..dst+strip.w as usize].copy_from_slice(&filtered[src..src+strip.w as usize]);
                }
            }
            if cache_rows {
                if !(self.check)() {return None;}
                self.rows.save(key,mid,horizontal,self.schedule.row_bytes);
            }
            term
        };
        if direct {
            // Identity interpolation. The GPU still checks every result
            // for nonfinite values and keeps the entire true FIR support.
            for j in (0..cell.len()).step_by(cell.w as usize) {
                if !(self.check)() {return None;}
                for (i,&v) in term[j..j+cell.w as usize].iter().enumerate() {
                    sums[(j+i)*3+channel]+=weight*v;
                }
            }
            return Some(());
        }
        if self.v18 && matches!(d,2|4) {
            let slot=&mut filters[usize::from(d==4)];
            if slot.is_none() {*slot=Some(Interpolation::new(cell,target,size,d)?);}
            return slot.as_mut()?.accumulate(&term,target,channel,weight,sums,self.check);
        }
        // Exactly the export interpolation order and signed accumulation.
        let columns:Vec<_>=(cell.x..cell.end_x()).map(|x|sample_axis(x,size[0],d)).collect();
        for y in cell.y..cell.end_y() {
            if !(self.check)() {return None;}
            let (top,bottom,wy)=sample_axis(y,size[1],d);
            for (i,&(left,right,wx)) in columns.iter().enumerate() {
                let a=term[target.index(left,top)]*(1.-wx)+term[target.index(right,top)]*wx;
                let b=term[target.index(left,bottom)]*(1.-wx)+term[target.index(right,bottom)]*wx;
                sums[(cell.index(cell.x,y)+i)*3+channel]+=weight*(a*(1.-wy)+b*wy);
            }
        }
        Some(())
    }

    fn physical(&mut self,cell:Area,rolling:bool,prior:&mut Option<(Area,Vec<f32>)>)->Option<Vec<f32>> {
        // Below the quarter-resolution threshold sigma < 24. This covers
        // the full ceil(3*sigma) FIR plus box and interpolation neighbours.
        let source=cell.expand(self.raw_halo,self.full).aligned(self.full,4);
        #[cfg(not(feature = "resource-audit"))]
        if self.packed_scratch.capacity()*4 > self.packed_limit {
            self.packed_scratch = Vec::new();
        }
        let mut fresh=0;
        let raw=scatter_next(source,prior.take(),|missing|{
            fresh=missing.len();
            self.scatter(missing,false)
        })?;
        self.work.continuation_hit_pixels+=(source.len()-fresh) as u64;
        let log=self.finish_raw(cell,source,&raw)?;
        if rolling {*prior=Some((source,raw));}
        Some(log)
    }

    #[cfg(not(feature = "resource-audit"))]
    fn finish_raw_batched(
        &mut self,
        cell: Area,
        source: Area,
        raw: &[f32],
        components: &[spektrafilm_gpu::HalationComponentGpu; 4],
        scale: [f32; 3],
        normalize: bool,
    ) -> Option<Option<Vec<f32>>> {
        if !(self.transport && self.geometry && self.v18) {
            return Some(None);
        }
        let align_f32 = self.gpu.storage_offset_align_f32() as usize;
        struct PlanEntry {
            target: Area,
            size: [u32; 2],
            d: u32,
            c: usize,
            k: usize,
            radius: u32,
            reduced: f32,
            weight: f32,
            plane_slot: usize,
        }
        #[derive(Clone, Copy)]
        struct InputPlane {
            d: u32,
            c: usize,
            area: Area,
            max_radius: u32,
            in_offset_f32: usize,
        }
        let mut entries = Vec::with_capacity(12);
        let mut planes: [Option<InputPlane>; 9] = [None; 9];
        let mut out_cursor: usize = 0;
        let mut max_mid_floats: usize = 0;

        for (k, component) in components.iter().enumerate() {
            for c in 0..3 {
                let sigma = component.sigma_px[c];
                let d = spektrafilm_gpu::optical_blur_factor(sigma);
                let d_idx = match d {
                    1 => 0,
                    2 => 1,
                    4 => 2,
                    _ => return Some(None),
                };
                let reduced = sigma / d as f32;
                let Some(radius) = spektrafilm_gpu::back_reflection_fir_radius(reduced) else {
                    return None;
                };
                let size = self.full.map(|v| v.div_ceil(d));
                let direct = d == 1;
                let dim = |start: u32, end: u32, n: u32| {
                    if direct {
                        return (start, end - start);
                    }
                    let a = sample_axis(start, n, d).0;
                    (a, sample_axis(end - 1, n, d).1 + 1 - a)
                };
                let (x, w) = dim(cell.x, cell.end_x(), size[0]);
                let (y, h) = dim(cell.y, cell.end_y(), size[1]);
                let target = Area { x, y, w, h };
                let area = target.expand(radius, size);
                let mid = Area { x, w, ..area };
                if mid.len() > 1024 * 1024 || area.w == 0 {
                    return None;
                }
                if !WgpuBackend::preview_resident_pair_fits([area.w, area.h], [w, h], radius) {
                    return Some(None);
                }
                if d != 4 {
                    if area.x * d < source.x
                        || area.y * d < source.y
                        || (area.end_x() * d).min(self.full[0]) > source.end_x()
                        || (area.end_y() * d).min(self.full[1]) > source.end_y()
                    {
                        return None;
                    }
                }
                let plane_slot = d_idx * 3 + c;
                match &mut planes[plane_slot] {
                    Some(existing) => {
                        if radius > existing.max_radius {
                            existing.area = area;
                            existing.max_radius = radius;
                        }
                    }
                    slot @ None => {
                        *slot = Some(InputPlane {
                            d,
                            c,
                            area,
                            max_radius: radius,
                            in_offset_f32: 0,
                        });
                    }
                }
                out_cursor = out_cursor.checked_add(target.len().next_multiple_of(align_f32))?;
                entries.push(PlanEntry {
                    target,
                    size,
                    d,
                    c,
                    k,
                    radius,
                    reduced,
                    weight: component.weight[c],
                    plane_slot,
                });
            }
        }

        // Verify all terms fit against their shared (d, c) union plane.
        for e in &entries {
            let union = planes[e.plane_slot]?.area;
            let mid_len = (e.target.w as usize).checked_mul(union.h as usize)?;
            if mid_len > 1024 * 1024 {
                return Some(None);
            }
            if !WgpuBackend::preview_resident_pair_fits(
                [union.w, union.h],
                [e.target.w, e.target.h],
                e.radius,
            ) {
                return Some(None);
            }
            max_mid_floats = max_mid_floats.max(mid_len);
        }

        let mut in_cursor: usize = 0;
        for slot in &mut planes {
            if let Some(p) = slot.as_mut() {
                p.in_offset_f32 = in_cursor;
                in_cursor = in_cursor.checked_add(p.area.len().next_multiple_of(align_f32))?;
            }
        }

        let raw_floats = cell.len().checked_mul(3)?;
        let raw_planes = if let (Some(p0), Some(p1), Some(p2)) = (planes[0], planes[1], planes[2]) {
            Some([
                [u32::try_from(p0.in_offset_f32).ok()?, p0.area.w, cell.x - p0.area.x, cell.y - p0.area.y],
                [u32::try_from(p1.in_offset_f32).ok()?, p1.area.w, cell.x - p1.area.x, cell.y - p1.area.y],
                [u32::try_from(p2.in_offset_f32).ok()?, p2.area.w, cell.x - p2.area.x, cell.y - p2.area.y],
            ])
        } else {
            None
        };
        let (raw_offset_f32, total_in_floats) = if raw_planes.is_some() {
            (0usize, in_cursor.next_multiple_of(align_f32))
        } else {
            let off = in_cursor;
            (off, off.checked_add(raw_floats)?.next_multiple_of(align_f32))
        };
        // Conservative byte envelope check matching WgpuBackend::preview_physical_block.
        let est_bytes = (total_in_floats as u64)
            .checked_add(out_cursor as u64)?
            .checked_add(max_mid_floats as u64)?
            .checked_add(raw_floats as u64)?
            .checked_mul(4)?;
        if est_bytes > 26 << 20 {
            return Some(None);
        }

        let mut packed_inputs = std::mem::take(&mut self.packed_scratch);
        if packed_inputs.capacity() < total_in_floats {
            drop(std::mem::take(&mut packed_inputs));
            let Some(fresh) = zeros(total_in_floats) else {
                return Some(None);
            };
            packed_inputs = fresh;
        } else {
            // Every logical span is overwritten; only padding is retained.
            packed_inputs.resize(total_in_floats, 0.0);
        }
        let bands = spektrafilm_gpu::PreviewBands::for_pixels(source.len());
        let stripes = bands.stripes();
        for plane in planes.into_iter().flatten() {
            if !(self.check)() {
                return None;
            }
            let slice = &mut packed_inputs[plane.in_offset_f32..plane.in_offset_f32 + plane.area.len()];
            if plane.d == 4 {
                self.box_strip(plane.area, plane.c, slice, raw, source)?;
            } else if plane.d == 1 {
                let area = plane.area;
                let c = plane.c;
                let row_w = area.w as usize;
                if stripes > 1 && area.h >= stripes as u32 * 2 && area.len() >= 65_536 {
                    let rows_per = (area.h as usize).div_ceil(stripes);
                    let items: Vec<(u32, &mut [f32])> = slice
                        .chunks_mut(rows_per * row_w)
                        .enumerate()
                        .map(|(i, sl)| (area.y + (i * rows_per) as u32, sl))
                        .collect();
                    bands.run_many(items, |(y0, sl)| {
                        for (dy, dst_row) in sl.chunks_exact_mut(row_w).enumerate() {
                            let src = source.index(area.x, y0 + dy as u32) * 3;
                            for (p, rgb) in dst_row.iter_mut().zip(raw[src..].chunks_exact(3)) {
                                *p = 0.0 + rgb[c];
                            }
                        }
                    });
                } else {
                    for y in area.y..area.end_y() {
                        let src = source.index(area.x, y) * 3;
                        let out = area.index(area.x, y);
                        for (p, rgb) in slice[out..out + row_w]
                            .iter_mut()
                            .zip(raw[src..].chunks_exact(3))
                        {
                            *p = 0.0 + rgb[c];
                        }
                    }
                }
            } else {
                let area = plane.area;
                let d = plane.d;
                let c = plane.c;
                let row_w = area.w as usize;
                if stripes > 1 && area.h >= stripes as u32 * 2 && area.len() >= 16_384 {
                    let rows_per = (area.h as usize).div_ceil(stripes);
                    let items: Vec<(u32, &mut [f32])> = slice
                        .chunks_mut(rows_per * row_w)
                        .enumerate()
                        .map(|(i, sl)| (area.y + (i * rows_per) as u32, sl))
                        .collect();
                    bands.run_many(items, |(y0, sl)| {
                        for (dy, dst_row) in sl.chunks_exact_mut(row_w).enumerate() {
                            let yy = y0 + dy as u32;
                            for (dx, p) in dst_row.iter_mut().enumerate() {
                                *p = reduce(raw, source, area.x + dx as u32, yy, d, c);
                            }
                        }
                    });
                } else {
                    for yy in area.y..area.end_y() {
                        for xx in area.x..area.end_x() {
                            slice[area.index(xx, yy)] = reduce(raw, source, xx, yy, d, c);
                        }
                    }
                }
            }
        }
        if !(self.check)() {
            return None;
        }
        if raw_planes.is_none() {
            let raw_dst = &mut packed_inputs[raw_offset_f32..raw_offset_f32 + raw_floats];
            copy_rgb(raw, source, raw_dst, cell);
        }

        let mut gpu_terms = Vec::with_capacity(entries.len());
        for e in &entries {
            let p = planes[e.plane_slot]?;
            gpu_terms.push(spektrafilm_gpu::PreviewPhysicalTerm {
                in_offset_f32: u32::try_from(p.in_offset_f32).ok()?,
                extent: [p.area.w, p.area.h],
                crop: [
                    e.target.x - p.area.x,
                    e.target.y - p.area.y,
                    e.target.w,
                    e.target.h,
                ],
                target: [e.target.x, e.target.y, e.target.w, e.target.h],
                grid: e.size,
                d: e.d,
                channel: e.c as u32,
                component: e.k as u32,
                sigma: e.reduced,
                weight: e.weight,
            });
        }

        let block = spektrafilm_gpu::PreviewPhysicalBlock {
            cell: cell.rect(),
            raw_offset_f32: u32::try_from(raw_offset_f32).ok()?,
            raw_planes,
            scale,
            normalize,
            linear_output: self.export_log,
        };
        let result = self.gpu.preview_physical_block(&packed_inputs, &gpu_terms, block, self.check);
        self.packed_scratch = packed_inputs;
        match result {
            Some(log) if self.export_log => self.finish_export_log(log).map(Some),
            Some(log) => Some(Some(log)),
            None if !(self.check)() || !self.gpu.is_healthy() => None,
            None => Some(None),
        }
    }

    // Full-resolution physical exports pack the blend using a fixed f32
    // polynomial. GPU log() has different rounding, amplified by grain.
    // Reuse the mapped result in place on both physical preview routes.
    fn finish_export_log(&mut self, mut data: Vec<f32>) -> Option<Vec<f32>> {
        use rayon::prelude::*;
        if !(self.check)() { return None; }
        let valid = data.par_chunks_mut(32 * 1024).all(|chunk| {
            if !spektrafilm_gpu::finite_f32(chunk) { return false; }
            for v in chunk {
                *v = crate::gpu_spatial::bands::fast_log10_f32(v.max(1e-10));
            }
            true
        });
        (valid && (self.check)()).then_some(data)
    }

    fn finish_raw(&mut self,cell:Area,source:Area,raw:&[f32])->Option<Vec<f32>> {
        let (components,scale,normalize)=self.pipe.gpu_physical_components(self.full[0],self.full[1])?;
        #[cfg(not(feature = "resource-audit"))]
        if let Some(log) = self.finish_raw_batched(cell, source, raw, &components, scale, normalize)? {
            return Some(log);
        }
        #[cfg(not(feature = "resource-audit"))]
        {
            self.packed_scratch = Vec::new();
            self.gpu.release_physical_surfaces();
        }
        let mut sums=zeros(cell.len()*3)?;
        let mut filters=[None,None];
        for (k,component) in components.iter().enumerate() {
            for c in 0..3 {
                if !(self.check)() {return None;}
                self.component(cell,raw,source,c,k,component.sigma_px[c],component.weight[c],&mut sums,&mut filters)?;
            }
        }
        if !spektrafilm_gpu::finite_f32(&sums) {return None;}
        for y in cell.y..cell.end_y() {
            if !(self.check)() {return None;}
            for x in cell.x..cell.end_x() {
                for c in 0..3 {
                    let i=cell.index(x,y)*3+c;
                    let v=raw[source.index(x,y)*3+c]+scale[c]*sums[i].max(0.);
                    sums[i]=if normalize {v*(1./(1.+scale[c]))} else {v};
                }
            }
        }
        if self.export_log { return self.finish_export_log(sums); }
        if self.transport {
            let mut data=zeros(sums.len())?;
            let mut tile=PreviewOutput::for_region(&sums,self.full,cell.rect(),cell.rect(),&mut data)?;
            self.session.preview_spatial_into(&mut tile,self.gpu,None,true,&mut *self.check)?;
            return Some(data);
        }
        let log=self.pipe.process_gpu_spatial_endpoint_controlled(&sums,cell.w,cell.h,
            cell.tile(self.full),self.gpu,None,true,&mut *self.check)?;
        Some(log.data.into_iter().map(|v|v as f32).collect())
    }
}

fn reduce(raw:&[f32],area:Area,x:u32,y:u32,d:u32,c:usize)->f32 {
    let w=d.min(area.end_x()-x*d);
    let h=d.min(area.end_y()-y*d);
    let mut sum=0.;
    for yy in y*d..y*d+h {
        for xx in x*d..x*d+w {sum+=raw[area.index(xx,yy)*3+c];}
    }
    sum*(1./(w*h) as f32)
}

fn sample_axis(px:u32,n:u32,d:u32)->(u32,u32,f32) {
    let p=((px as f32+0.5)/d as f32-0.5).clamp(0.,(n-1) as f32);
    let i=p as u32;
    (i,(i+1).min(n-1),p-i as f32)
}

// All components at the same scale and phase share the two index tables.
// Only the two horizontal interpolants survive from one output row to the
// next. Reset row identities for every kernel. Weighted f32 operations stay
// in their original order, including at signed weights and clamped edges.
struct Interpolation {
    target: Area,
    columns: Vec<(u32,u32,f32)>,
    rows: Vec<(u32,u32,f32)>,
    top: Vec<f32>,
    bottom: Vec<f32>,
}

impl Interpolation {
    fn new(cell:Area,target:Area,size:[u32;2],d:u32)->Option<Self> {
        let offsets=|start:u32,count:u32,n:u32,origin:u32|{
            (start..start+count).map(|i|{
                let (a,b,t)=sample_axis(i,n,d);
                (a-origin,b-origin,t)
            }).collect::<Vec<_>>()
        };
        Some(Self {
            target,
            columns:offsets(cell.x,cell.w,size[0],target.x),
            rows:offsets(cell.y,cell.h,size[1],target.y),
            top:zeros(cell.w as usize)?,bottom:zeros(cell.w as usize)?,
        })
    }

    fn accumulate(&mut self, term:&[f32],target:Area,channel:usize,weight:f32,sums:&mut [f32],
        check:&mut dyn FnMut()->bool)->Option<()> {
        let w=self.columns.len();
        if self.target!=target || term.len()!=target.len() || sums.len()!=3*w*self.rows.len() {return None;}
        let fill=|y:u32,dst:&mut [f32]|{
            let row=&term[y as usize*target.w as usize..];
            for (v,&(a,b,wx)) in dst.iter_mut().zip(&self.columns) {
                *v=row[a as usize]*(1.-wx)+row[b as usize]*wx;
            }
        };
        let (mut lo,mut hi)=(u32::MAX,u32::MAX);
        for (&(a,b,wy),out) in self.rows.iter().zip(sums.chunks_exact_mut(w*3)) {
            if !check() {return None;}
            if a!=lo {
                if a==hi {
                    std::mem::swap(&mut self.top,&mut self.bottom);
                    hi=lo;
                } else {fill(a,&mut self.top);}
                lo=a;
            }
            if b!=hi {
                fill(b,&mut self.bottom);
                hi=b;
            }
            for ((rgb,&u),&v) in out.chunks_exact_mut(3).zip(&self.top).zip(&self.bottom) {
                rgb[channel]+=weight*(u*(1.-wy)+v*wy);
            }
        }
        Some(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ordinary_adjacent_rows_keep_their_read_halos() {
        let full=[6144,8192];
        let proof=Area{x:2976,y:3968,w:496,h:496}.expand(262,full);
        let plan=Schedule::ordinary(full,176,proof,Some(proof),287,960,64<<20);
        let cells:Vec<_>=plan.log.cells(proof,full).collect();
        let mut path=cells.clone();
        snake(&mut path);
        let reused=|p:&[Area]|p.windows(2).map(|v|
            v[0].expand(287,full).clip(v[1].expand(287,full)).len()).sum::<usize>();
        assert!(reused(&path)>reused(&cells));
        snake(&mut path);
        assert_eq!(path,cells);
        let mut holes=path.into_iter().step_by(2).collect::<Vec<_>>();
        let expected=holes.clone();
        snake(&mut holes);
        snake(&mut holes);
        assert_eq!(holes,expected);
    }

    #[test]
    fn ordinary_prefix_never_borrows_suffix_or_display_bytes() {
        assert!(Cache::new(0,0).ordinary.is_none());
        for fields in [0,1,16*MIB+7,48*MIB,110*MIB,180*MIB] {
            for budget in 332..=512 {
                let cap=u64::from(budget)*MIB;
                if LOG_WORKSPACE+fields>cap {continue;}
                let limit=cache_bytes(budget,fields);
                let p=ordinary_budget(budget,fields);
                assert!((SIDE..=960).contains(&p.side));
                assert!((limit..=limit+BOX_CACHE as u64).contains(&(p.log_bytes as u64)));
                assert!(p.peak<=cap);
                assert_eq!(p.peak,(96+12+44)*MIB+fields+p.log_bytes as u64
                    +u64::from(p.side).pow(2)*PREFIX_BPP);
            }
        }
        assert_eq!(ordinary_budget(512,MIB).side,WIDE_SIDE);
    }

    #[test]
    fn compact_prefix_only_reclaims_rgb_work_when_original_fields_need_it() {
        let fields=196*MIB+37728+4096;
        assert!(COMPACT_WORKSPACE+fields<505*MIB && LOG_WORKSPACE+fields>512*MIB);
        assert!(Cache::new(0,fields).ordinary.is_none());
        assert_eq!(prefix_side(0,fields),SIDE);
        crate::preview_experiment::with_mask(31,||{
            assert_eq!(prefix_side(512,fields),SIDE);
            assert!(ordinary_budget(512,fields).peak>512*MIB);
        });
        for budget in 332..=512 {
            let cap=u64::from(budget)*MIB;
            let previous=cap-LOG_WORKSPACE;
            assert_eq!(prefix_side(budget,previous),SIDE);
            assert!(ordinary_budget(budget,previous).side>=SIDE);
            for live in [previous+1,cap-COMPACT_WORKSPACE,cap-COMPACT_WORKSPACE+1] {
                let cache=Cache::new(budget,live);
                let plan=cache.ordinary.unwrap();
                assert_eq!(prefix_side(budget,live),COMPACT_SIDE);
                assert_eq!(plan.side,COMPACT_SIDE);
                assert_eq!(cache.limit,0);
                assert!(plan.log_bytes<=BOX_CACHE);
                assert_eq!(plan.peak,COMPACT_WORKSPACE+live+plan.log_bytes as u64);
                assert_eq!(plan.peak<=cap,COMPACT_WORKSPACE+live<=cap);
            }
        }
    }

    #[test]
    fn adjacent_physical_core_scatter_matches_fresh_crops_in_both_directions() {
        let full=[1161,1087];
        let frame=Area{x:0,y:0,w:full[0],h:full[1]};
        let values=|r:Area| {
            let mut rgb=vec![0.;r.len()*3];
            for y in r.y..r.end_y() {
                for x in r.x..r.end_x() {
                    let i=r.index(x,y)*3;
                    rgb[i..i+3].copy_from_slice(&[x as f32,y as f32,-(frame.index(x,y) as f32)]);
                }
            }
            rgb
        };
        let mut cells:Vec<_>=Grid::fixed(512).cells(frame,full).collect();
        snake(&mut cells);
        for _ in 0..2 {
            let mut previous=None;
            let (mut baseline,mut submitted,mut calls)=(0,0,0);
            for &cell in &cells {
                let area=cell.expand(68,full).aligned(full,4);
                baseline+=area.expand(32,full).len();
                let raw=scatter_next(area,previous,|r| {
                    calls+=1;
                    submitted+=r.expand(32,full).len();
                    Some(values(r))
                }).unwrap();
                assert_eq!(raw,values(area));
                previous=Some((area,raw));
            }
            assert!(calls<=cells.len() && submitted*100<baseline*85);
            let (a,v)=previous.unwrap();
            let cached=scatter_next(a,Some((a,v)),|_|panic!("fully covered")).unwrap();
            assert_eq!(cached,values(a));
            cells.reverse();
        }
        let prior=Area{x:0,y:0,w:580,h:580};
        let next=Area{x:444,y:0,w:648,h:580};
        assert!(scatter_next(next,Some((prior,values(prior))),|_|None).is_none());
        let diagonal=Area{y:444,..next};
        assert!(scatter_next(diagonal,Some((prior,values(prior))),|r|{
            assert_eq!(r,diagonal);
            None
        }).is_none());
    }

    #[test]
    fn partial_scatter_reuse_preserves_all_global_boxes_including_odd_edges() {
        let cell=Area{x:100,y:96,w:131,h:127};
        let q=cell.quarter();
        for source in [
            Area{x:0,y:0,w:160,h:223},
            Area{x:148,y:0,w:83,h:223},
            Area{x:0,y:0,w:231,h:176},
            Area{x:0,y:160,w:231,h:63},
        ] {
            let (a,b)=cell.shared_strip(source).unwrap();
            assert_eq!(a.clip(source),a);
            assert_eq!(b.clip(source).len(),0);
            assert_eq!(a.len()+b.len(),cell.len());
            assert_eq!(a.quarter().clip(b.quarter()).len(),0);
            let src:Vec<_>=(0..cell.len()*3).map(|i|((i%137)as f32-51.)/37.).collect();
            let values=|v:Area|{
                let t=v.quarter();
                let mut pixels=vec![0.;v.len()*3];
                copy_rgb(&src,cell,&mut pixels,v);
                let mut out=vec![0.;t.len()*3];
                for y in t.y..t.end_y() {for x in t.x..t.end_x() {for c in 0..3 {
                    out[t.index(x,y)*3+c]=reduce(&pixels,v,x,y,4,c);
                }}}
                out
            };
            let mut compact=vec![f32::NAN;q.len()*3];
            for r in [a,b] {copy_rgb(&values(r),r.quarter(),&mut compact,q);}
            assert_eq!(compact,values(cell));
        }
        for bad in [cell,Area{x:100,y:96,w:16,h:128},Area{x:112,y:128,w:112,h:64},
            Area{x:0,y:0,w:177,h:223},Area{x:256,y:0,w:16,h:36}] {
            assert!(cell.shared_strip(bad).is_none());
        }
    }

    #[test]
    fn charged_halo_prefers_reusable_end_and_ignores_unusable_or_empty_windows() {
        let full=[512,224];
        let row=[64,128,192].map(|x|Area{x,y:64,w:64,h:64});
        let area=Area{x:256,y:64,w:64,h:64}.expand(12,full);
        for scattered in [true,false] {
            let prior=Continuation{area,pixels:Vec::with_capacity(area.len()*3),scattered};
            assert_eq!(prior.bytes(),prior.pixels.capacity()*4);
            let mut cells=row;
            prior.orient(&mut cells,full,12,0);
            assert_eq!(cells,[row[2],row[1],row[0]]);
            prior.orient(&mut [],full,12,0);
            if !scattered { // A smaller RGB window cannot donate storage.
                let small=Continuation{pixels:Vec::with_capacity(1),..prior};
                let mut cells=row;
                small.orient(&mut cells,full,12,0);
                assert_eq!(cells,row);
            } else {
                // Diagonal RAW overlap would need two scatter submissions.
                let diagonal=Continuation{area:Area{y:area.y+12,..area},..prior};
                let mut cells=row;
                diagonal.orient(&mut cells,full,12,0);
                assert_eq!(cells,row);
            }
        }
    }

    #[test]
    fn continuation_enters_at_all_four_corners_without_losing_a_strip() {
        let full=[512,512];
        // Keep every donor away from true edges. A clipped RGB window
        // cannot retain its contents when the next input needs more capacity.
        let at=|x:u32,y|Area{x:x+64,y,w:64,h:64};
        let route=[at(64,64),at(128,64),at(128,128),at(64,128)];
        for scattered in [false,true] {
            for (x,y,first) in [(0,64,0),(192,64,1),(192,128,2),(0,128,3)] {
                let area=at(x,y).expand(12,full);
                let prior=Continuation{area,pixels:Vec::with_capacity(area.len()*3),scattered};
                let mut cells=route;
                prior.orient(&mut cells,full,12,0);
                assert_eq!(cells[0],route[first]);
                for c in route {assert_eq!(cells.iter().filter(|&&k|k==c).count(),1);}
                let mut prev=area;
                for c in cells {
                    let r=c.expand(12,full);
                    assert_eq!(r.edge_strip(prev,12).unwrap().0.len(),24*88);
                    prev=r;
                }
            }
        }
    }

    #[test]
    fn row_interpolation_is_bit_exact_across_components_and_clipped_phases() {
        let frame=Area{x:0,y:0,w:197,h:141};
        for cell in [frame,Area{x:10,y:7,w:95,h:63},Area{x:195,y:139,w:2,h:2}] {
            for d in [2,4] {
                let size=[frame.w.div_ceil(d),frame.h.div_ceil(d)];
                let x=sample_axis(cell.x,size[0],d).0;
                let y=sample_axis(cell.y,size[1],d).0;
                let target=Area{x,y,w:sample_axis(cell.end_x()-1,size[0],d).1+1-x,
                    h:sample_axis(cell.end_y()-1,size[1],d).1+1-y};
                let mut lut=Interpolation::new(cell,target,size,d).unwrap();
                let mut actual=vec![0.;cell.len()*3];
                let mut expected=actual.clone();
                for (j,weight) in [0.1875,-0.5,1.0331,-0.1875,0.3,1.142].into_iter().enumerate() {
                    let input:Vec<_>=(0..target.len()).map(|i|(((j+31)*i+11*j)%113)as f32/71.-0.25).collect();
                    lut.accumulate(&input,target,j%3,weight,&mut actual,&mut ||true).unwrap();
                    for yy in cell.y..cell.end_y() {
                        let (t,b,ty)=sample_axis(yy,size[1],d);
                        for xx in cell.x..cell.end_x() {
                            let (l,r,tx)=sample_axis(xx,size[0],d);
                            let a=input[target.index(l,t)]*(1.-tx)+input[target.index(r,t)]*tx;
                            let z=input[target.index(l,b)]*(1.-tx)+input[target.index(r,b)]*tx;
                            expected[cell.index(xx,yy)*3+j%3]+=weight*(a*(1.-ty)+z*ty);
                        }
                    }
                }
                assert!(actual.iter().zip(&expected).all(|(a,b)|a.to_bits()==b.to_bits()));
                let same=actual.clone();
                assert!(lut.accumulate(&vec![0.;target.len()],target,2,1.,&mut actual,&mut ||false).is_none());
                assert_eq!(actual,same);
            }
        }
    }

    #[test]
    fn odd_and_clipped_regions_have_one_absolute_box_grid() {
        let full=[1235,581];
        let frame=Area{x:0,y:0,w:full[0],h:full[1]};
        let input:Vec<_>=(0..frame.len()*3).map(|i|(i%151) as f32/127.).collect();
        for target in [frame,Area{x:453,y:95,w:551,h:417},Area{x:1226,y:574,w:9,h:7}] {
            let mut out=vec![f32::NAN;target.len()*3];
            for cell in Grid::fixed(512).cells(target,full) {
                let mut partial=zeros(cell.len()*3).unwrap();
                copy_rgb(&input,frame,&mut partial,cell);
                copy_rgb(&partial,cell,&mut out,target);
                for d in [1,2,4] {
                    for y in cell.y/d..cell.end_y().div_ceil(d) {
                        for x in cell.x/d..cell.end_x().div_ceil(d) {
                            let a=reduce(&partial,cell,x,y,d,1);
                            assert_eq!(a,reduce(&input,frame,x,y,d,1));
                        }
                    }
                }
            }
            for y in target.y..target.end_y() {
                for x in target.x..target.end_x() {
                    assert_eq!(input[frame.index(x,y)*3+1],out[target.index(x,y)*3+1]);
                }
            }
        }
    }

    #[test]
    fn extra_ram_never_displaces_log_workspace_or_actual_fields() {
        for fields in [0, 36*MIB, 108*MIB+32544, 144*MIB] {
            let mut previous=0;
            for budget in 336..=512 {
                let limit=cache_bytes(budget,fields);
                assert!(limit>=previous && limit<=48*MIB);
                assert!(limit==0 || LOG_WORKSPACE+fields+limit<=u64::from(budget)*MIB);
                previous=limit;
            }
        }
    }

    #[test]
    fn cache_hits_are_read_before_a_miss_can_evict_the_next_cell() {
        let r=|x|Area{x,y:0,w:1,h:1};
        let mut blocks=Blocks::default();
        let mut out=[0.;9];
        let dest=Area{x:0,y:0,w:3,h:1};
        for i in [2,1] {blocks.put(r(i),vec![i as f32;3],24);}
        let missing=blocks.collect_misses(Grid::fixed(1).cells(dest,[3,1]),
            &mut ||true,|cell,data|copy_rgb(data,cell,&mut out,dest)).unwrap();
        assert_eq!(missing,vec![r(0)]);
        blocks.put(r(0),vec![0.;3],24);
        assert_eq!(blocks.evictions,1);
        assert_eq!(out,[0.,0.,0.,1.,1.,1.,2.,2.,2.]);
        let mut checks=0;
        assert!(blocks.collect_misses(Grid::fixed(1).cells(dest,[3,1]),
            &mut ||{checks+=1;checks==1},|_,_|{}).is_none());
        assert_eq!(checks,2);
    }

    #[test]
    fn prefix_lru_uses_allocated_capacity_and_drops_both_surfaces() {
        let mut cache=Cache::new(512,0);
        let cell=|x|Area{x,y:0,w:1,h:1};
        for x in 0..300 {cache.log.put(cell(x),vec![0.;3],768);}
        assert_eq!(cache.log.bytes,768);
        assert!(cache.log.get(cell(0)).is_none());
        assert!(cache.log.get(cell(299)).is_some());
        cache.boxes.put(cell(0),vec![1.;3],32);
        cache.rows.save([1,2,3],cell(0),vec![4.],1024);
        assert!(!cache.rows.empty());
        cache.clear();
        assert_eq!(cache.log.bytes+cache.boxes.bytes,0);
        assert!(cache.empty());
    }
}

#[test]
fn merged_box_strips_keep_edges_and_reject_excess_halo_or_center() {
    let a=Area{x:0,y:4,w:37,h:101};
    let b=Area{x:37,y:4,w:49,h:101};
    let center=Area{x:0,y:430,w:300,h:50};
    let full=[341,480];
    let joined=a.joined_boxes(b,full,center,20,480).unwrap();
    assert_eq!(joined,Area{x:0,y:16,w:341,h:404});
    let transpose=|r:Area|Area{x:r.y,y:r.x,w:r.h,h:r.w};
    let col=|next:Area,limit:u32|transpose(a).joined_boxes(transpose(next),
        [full[1],full[0]],transpose(center),20,limit);
    assert_eq!(col(b,480),Some(transpose(joined)));
    assert!(col(b,439).is_none());
    assert!(col(Area{x:38,..b},480).is_none());
    assert!(col(Area{y:5,..b},480).is_none());
    assert!(a.joined_boxes(b,full,center,20,439).is_none());
    assert!(a.joined_boxes(b,full,Area{y:419,..center},20,480).is_none());
    assert!(a.joined_boxes(Area{x:38,..b},full,center,20,480).is_none());
    let q=joined.quarter();
    let source:Vec<f32>=(0..q.len()*3).map(|i|i as f32).collect();
    for cell in [a,b] {
        let mut rgb=vec![0.;cell.len()*3];
        copy_rgb(&source,q,&mut rgb,cell);
        for y in cell.y..cell.end_y() {
            for x in cell.x..cell.end_x() {
                for c in 0..3 {assert_eq!(rgb[cell.index(x,y)*3+c],source[q.index(x,y)*3+c]);}
            }
        }
    }
}
