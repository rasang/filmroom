//! Split only expensive previews. FilmLog is the same f32 boundary used by
//! export. No independently metered crops, local RNG origins or smaller PSFs.
//! A prefix scope ends before a suffix scope can own any GPU scratch.
use std::collections::VecDeque;
use spektrafilm_core::pipeline::{DiffusionScatteredFields, Pipeline, TileContext, TileCore};
use spektrafilm_gpu::{CheckedPreviewFields, PreviewCameraField, PreviewOutput, wgpu_backend::WgpuBackend};

mod schedule;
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

fn layout(pipe:&Pipeline,full:[u32;2])->Option<(bool,u32,u32,u32)> {
    if full.contains(&0) || pipe.donor_grain.is_some() || pipe.params.gpu_render_mode.is_reference()
        || pipe.gpu_diffusion_plans(full[0],full[1]).1.is_some() { return None; }
    let pitch=pipe.params.camera.pixel_size_um_override.unwrap_or_else(||
        pipe.params.camera.film_format_mm*1000./full[0].max(full[1]) as f32);
    let (front,_)=pipe.gpu_preview_split_halos(pitch);
    let physical=front>240 && pipe.gpu_physical_components(full[0],full[1]).is_some();
    let scatter_halo=if physical {pipe.gpu_scattered_raw_halo(full[0],full[1])} else {0};
    let margin=if physical {scatter_halo.checked_add(80)?} else {front};
    let step=SIDE.checked_sub(margin.checked_mul(2)?)?.min(PATCH)/4*4;
    if step<32 {return None;}
    Some((physical,step,front,scatter_halo))
}

pub(crate) fn supported(pipe:&Pipeline, full:[u32;2])->bool {
    layout(pipe,full).is_some()
}

pub(crate) fn original_plan(pipe: &Pipeline, full: [u32; 2], budget_mib: u32, binding: u64,
    fields: u64) -> Option<crate::gpu_export::TilePlan> {
    let [w,h] = full;
    if binding < 12*MIB || !supported(pipe,full) { return None; }
    let pitch = pipe.params.camera.pixel_size_um_override?;
    let (_,suffix) = pipe.gpu_preview_split_halos(pitch);
    let reserved = fields.checked_add(cache_bytes(budget_mib,fields))?;
    // One assembled log input up to 1 MP. Device scratch, scanner and
    // readback in the suffix are still charged by original_tile_plan.
    let peak = LOG_WORKSPACE.checked_add(reserved)?;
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

#[derive(Default)]
struct Blocks {
    items: VecDeque<(Area,Vec<f32>)>,
    bytes: usize,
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
            if let Some((_,v))=self.items.pop_back() { self.bytes-=v.capacity()*4; }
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
}

pub(crate) struct Cache {
    pub(crate) work: Work,
    schedule: Option<Schedule>,
    initial: Option<Area>,
    rows: Rows,
    log: Blocks,
    boxes: Blocks,
    limit: usize,
}

impl Cache {
    pub(crate) fn new(budget:u32,fields:u64)->Self {
        Self { work:Work::default(), schedule:None, initial:None, rows:Rows::default(),
            log:Blocks::default(), boxes:Blocks::default(), limit:cache_bytes(budget,fields) as usize }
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
        self.work=Work::default();
    }

    // This cache is private to a single source stamp, pipeline and optical
    // field. It is never handed to a different session or a different grade.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn region(&mut self, pipe:&Pipeline, gpu:&WgpuBackend, fields:&CheckedPreviewFields<DiffusionScatteredFields>,
        full:[u32;2], [x,y,w,h]:[u32;4], read:&mut dyn FnMut([u32;4])->Option<Vec<f32>>,
        check:&mut dyn FnMut()->bool) -> Option<Vec<f32>> {
        if w==0 || h==0 || x.checked_add(w)?>full[0] || y.checked_add(h)?>full[1]
            || u64::from(w)*u64::from(h)>crate::gpu_export::ZOOM_DISPATCH_PIXELS {return None;}
        self.assemble(pipe,gpu,fields,fields.camera_field(),full,Area{x,y,w,h},read,check)
    }

    #[allow(clippy::too_many_arguments)]
    fn assemble(&mut self,pipe:&Pipeline,gpu:&WgpuBackend,fields:&DiffusionScatteredFields,
        field_proof:Option<PreviewCameraField<'_>>,full:[u32;2],dest:Area,read:&mut dyn FnMut([u32;4])->Option<Vec<f32>>,
        check:&mut dyn FnMut()->bool)->Option<Vec<f32>> {
        if !check() || fields.enlarger.is_some() || pipe.params.gpu_render_mode.is_reference() {return None;}
        let (mut physical,mut step,front,mut scatter_halo)=layout(pipe,full)?;
        // A settled wide frame can sit just below the original 240 px
        // crossover. Use the physical route only inside the existing split,
        // and only when it increases usable core area.
        if self.initial.is_none() && crate::preview_experiment::hd()
            && !physical && front>=180 && pipe.gpu_physical_components(full[0],full[1]).is_some()
        {
            let halo=pipe.gpu_scattered_raw_halo(full[0],full[1]);
            let width=SIDE.saturating_sub(halo.saturating_add(80).saturating_mul(2)).min(PATCH)/4*4;
            if width>step {
                physical=true;
                step=width;
                scatter_halo=halo;
            }
        }
        let geometry=crate::preview_experiment::geometry() && physical;
        let (raw_halo,widest)=if geometry {
            supports(&pipe.gpu_physical_components(full[0],full[1])?.0)?
        } else {(76,None)};
        let mut out=zeros(dest.len()*3)?;
        let schedule=if let Some(plan)=self.schedule {
            plan
        } else {
            let plan=if geometry {
                Schedule::plan(full,step,dest,self.initial,widest,scatter_halo,self.limit)
            } else {
                let extra=if physical && front>1536 {self.limit.min(20 << 20)} else {0};
                Schedule{log:Grid::fixed(step),boxes:Grid::fixed((SIDE-2*scatter_halo).min(PATCH)/4),
                    log_bytes:self.limit-extra,box_bytes:BOX_CACHE+extra,row_bytes:0}
            };
            self.schedule=Some(plan);
            plan
        };
        self.work=Work::default();
        let transport=crate::preview_experiment::transport();
        // Reuse only immutable constants within this prefix. Scratch planes
        // and mapped readbacks are released before the following endpoint.
        #[cfg(not(feature="resource-audit"))]
        let _constants=(physical && transport).then(||gpu.preview_constants_scope());
        let mut pass=Pass{pipe,gpu,fields,field_proof,full,read,check,boxes:&mut self.boxes,scatter_halo,
            schedule,rows:&mut self.rows,work:&mut self.work,geometry,transport,raw_halo};
        let mut cells=schedule.log.cells(dest,full);
        // A miss near the top-left can evict a later hit in the same
        // request. Copy all existing intersections before admitting misses.
        // On an empty cache (always true for HD) keep a single streaming pass.
        let pin=geometry && !self.log.items.is_empty();
        let missing=if pin {
            self.log.collect_misses(&mut cells,pass.check,|cell,hit|{
                copy_rgb(hit,cell,&mut out,dest);
                pass.work.film_log_hit_pixels+=cell.clip(dest).len() as u64;
            })?
        } else {Vec::new()};
        for cell in missing.into_iter().chain(cells) {
            if !(pass.check)() {return None;}
            if !pin && let Some(hit)=self.log.get(cell) {
                copy_rgb(hit,cell,&mut out,dest);
                pass.work.film_log_hit_pixels+=cell.clip(dest).len() as u64;
                continue;
            }
            let pixels=if physical {pass.physical(cell)?} else {pass.log_core(cell,front)?};
            if pixels.len()!=cell.len()*3 || !spektrafilm_gpu::finite_f32(&pixels) || !(pass.check)() {return None;}
            copy_rgb(&pixels,cell,&mut out,dest);
            pass.work.film_log_blocks+=1;
            pass.work.film_log_pixels+=cell.len() as u64;
            if schedule.log_bytes!=0 {self.log.put(cell,pixels,schedule.log_bytes);}
        }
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
    cache.assemble(pipe,gpu,fields,checked,full,frame,&mut |[x,y,w,h]|{
        let r=Area{x,y,w,h};
        let mut pixels=zeros(r.len()*3)?;
        copy_rgb(input,frame,&mut pixels,r);
        Some(pixels)
    },check)
}

struct Pass<'a> {
    pipe:&'a Pipeline,
    gpu:&'a WgpuBackend,
    fields:&'a DiffusionScatteredFields,
    full:[u32;2],
    read:&'a mut dyn FnMut([u32;4])->Option<Vec<f32>>,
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
}

impl Pass<'_> {
    fn input(&mut self,r:Area)->Option<Vec<f32>> {
        if r.w>SIDE || r.h>SIDE || !(self.check)() {return None;}
        let v=(self.read)([r.x,r.y,r.w,r.h])?;
        (v.len()==r.len()*3 && (self.check)()).then_some(v)
    }

    fn log_core(&mut self,cell:Area,radius:u32)->Option<Vec<f32>> {
        let r=cell.expand(radius,self.full);
        let input=self.input(r)?;
        let crop=TileCore{x:cell.x-r.x,y:cell.y-r.y,width:cell.w,height:cell.h};
        let log=self.pipe.tap_export_log_core(&input,r.w,r.h,r.tile(self.full),crop,
            self.gpu,Some(self.fields),&mut *self.check)?;
        Some(log.data.into_iter().map(|v|v as f32).collect())
    }

    /// ScatteredRaw already includes global metering, headroom, diffusion,
    /// lens and scatter. The directional PSF must start here, not from RGB.
    fn scatter(&mut self,cell:Area,boxes:bool)->Option<Vec<f32>> {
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
            self.pipe.process_gpu_preview_spatial_into(&mut tile,self.gpu,Some(self.fields),false,&mut *self.check)?;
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
        let mut cells=self.schedule.boxes.cells(area,size);
        let mut copy=|b:Area,rgb:&[f32]|{
            let r=b.clip(area);
            for y in r.y..r.end_y() {
                for x in r.x..r.end_x() {dst[area.index(x,y)]=rgb[b.index(x,y)*3+channel];}
            }
        };
        let pin=self.geometry && !self.boxes.items.is_empty();
        let missing=if pin {
            self.boxes.collect_misses(&mut cells,self.check,&mut copy)?
        } else {Vec::new()};
        for b in missing.into_iter().chain(cells) {
            if !(self.check)() {return None;}
            if pin || self.boxes.get(b).is_none() {
                let cell=Area { x:b.x*4, y:b.y*4, w:(b.w*4).min(self.full[0]-b.x*4),
                    h:(b.h*4).min(self.full[1]-b.y*4) };
                // The center already has full-resolution ScatteredRaw. Reuse
                // it on completely covered boxes (including partial true edges).
                let local=cell.clip(source)==cell;
                let data=if self.transport && !local {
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
        k:usize, sigma:f32, weight:f32, sums:&mut [f32])->Option<()> {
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
                for yy in strip.y..strip.end_y() {
                    for xx in strip.x..strip.end_x() {
                        plane[strip.index(xx,yy)]=reduce(raw,source,xx,yy,d,channel);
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

    fn physical(&mut self,cell:Area)->Option<Vec<f32>> {
        let (components,scale,normalize)=self.pipe.gpu_physical_components(self.full[0],self.full[1])?;
        // Below the quarter-resolution threshold sigma < 24. This covers
        // the full ceil(3*sigma) FIR plus box and interpolation neighbours.
        let source=cell.expand(self.raw_halo,self.full).aligned(self.full,4);
        let raw=self.scatter(source,false)?;
        let mut sums=zeros(cell.len()*3)?;
        for (k,component) in components.iter().enumerate() {
            for c in 0..3 {
                if !(self.check)() {return None;}
                self.component(cell,&raw,source,c,k,component.sigma_px[c],component.weight[c],&mut sums)?;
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
        if self.transport {
            let mut data=zeros(sums.len())?;
            let mut tile=PreviewOutput::for_region(&sums,self.full,cell.rect(),cell.rect(),&mut data)?;
            self.pipe.process_gpu_preview_spatial_into(&mut tile,self.gpu,None,true,&mut *self.check)?;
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

#[cfg(test)]
mod tests {
    use super::*;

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
