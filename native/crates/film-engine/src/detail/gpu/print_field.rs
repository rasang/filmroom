//! Build the global print field without retaining two sets of Gaussian
//! scratch. All taps use global metering, RNG origins, pitch and film light.
use super::{CheckedPreviewFields,DiffusionScatteredFields,Pipeline,TileContext,WgpuBackend};
use crate::gpu_export::{TilePlan,ZOOM_DISPATCH_PIXELS};
use spektrafilm_core::pipeline::DiffusionScattered;
use spektrafilm_model::diffusion::{DownsampleAccumulator,preview_camera};

#[allow(clippy::too_many_arguments)]
pub(super) fn build(
    pipe:&Pipeline, front:&Pipeline, gpu:&WgpuBackend, full:[u32;2],
    pre:TilePlan, tile:TilePlan, halo:u32, staged:bool, budget:u32, main:u64,
    mut read:impl FnMut(u32,u32,u32,u32)->Option<Vec<f32>>,
    mut check:impl FnMut()->bool,
)->Option<DiffusionScatteredFields> {
    let [w,h]=full;
    let plan=pipe.gpu_diffusion_plans(w,h).1?;
    if !check() || plan.d==0 || w.div_ceil(plan.d)!=plan.small_w || h.div_ceil(plan.d)!=plan.small_h
        || pre.width==0 || pre.rows==0 || tile.width==0 || tile.rows==0 {return None;}
    let area=|x:u32,y:u32|u64::from(x)*u64::from(y);
    let limit=area(pre.expanded_width,pre.expanded_rows);
    let tile_limit=area(tile.expanded_width,tile.expanded_rows);
    if limit>ZOOM_DISPATCH_PIXELS || tile_limit>ZOOM_DISPATCH_PIXELS {return None;}
    let fields=front.original_camera_fields(full,[pre.width,pre.rows],limit,
        |x,y,a,b|if area(a,b)<=limit {read(x,y,a,b)} else {None},
        &mut check,gpu,|_|{},None,None,true)?;
    // Check actual capacity before allocating the next plane. Its 24 B/px
    // accumulator fits in the 36 B/px retained-field allowance. At finish,
    // drop the log cache first, then use the larger prepass reservation.
    let retained=fields.retained_working_bytes()?.checked_add(pipe.gpu_halation_working_bytes(w,h)?)?;
    if retained.checked_add(area(plan.small_w,plan.small_h).checked_mul(36)?)?>main
        || fields.enlarger.is_some() || !check() {return None;}
    let mut camera=CheckedPreviewFields::new(fields,|f|f.camera.as_ref().map(|c|&c.field))?;
    let mut acc=DownsampleAccumulator::new(w as usize,h as usize,plan.d as usize);
    let mut log=staged.then(||crate::wide_preview::Cache::new(budget,main));
    if let Some(cache)=&mut log {cache.set_visible([0,0,w,h]);}
    let mut y=0;
    while y<h {
        let y1=y+tile.rows.min(h-y);
        let mut x=0;
        while x<w {
            if !check() {return None;}
            let x1=x+tile.width.min(w-x);
            let tx=x.saturating_sub(halo);
            let ty=y.saturating_sub(halo);
            let tw=x1.saturating_add(halo).min(w)-tx;
            let th=y1.saturating_add(halo).min(h)-ty;
            if area(tw,th)>tile_limit {return None;}
            let context=TileContext {full_width:w,full_height:h,x:tx,y:ty};
            let tap=if let Some(cache)=&mut log {
                let input=cache.region(front,gpu,&camera,full,[tx,ty,tw,th],
                    &mut |[x,y,w,h]|read(x,y,w,h),&mut check)?;
                pipe.tap_print_from_film_log(&input,tw,th,context,gpu,&mut check)?
            } else {
                let input=read(tx,ty,tw,th)?;
                pipe.tap_gpu_resident_tile_f32_controlled(&input,tw,th,context,gpu,Some(&camera),
                    spektrafilm_gpu::ChainStop::PrintLinear,&mut check)?
            };
            if !check() {return None;}
            acc.add_tile(&tap,tx as usize,ty as usize,[x as usize,y as usize,x1 as usize,y1 as usize])?;
            x=x1;
        }
        y=y1;
    }
    drop(log);
    if !check() {return None;}
    let small=acc.finish();
    drop(acc);
    let field=preview_camera::blur(w.max(h),gpu,&small,&plan,&mut check,||{})?;
    if !check() {return None;}
    let mut fields=camera.take();
    fields.enlarger=Some(DiffusionScattered{disk:None,field,d:plan.d,small_w:plan.small_w,
        small_h:plan.small_h,p_s:plan.p_s,crop:None});
    Some(fields)
}
