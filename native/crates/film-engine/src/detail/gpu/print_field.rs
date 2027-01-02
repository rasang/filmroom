//! Build the global print field without retaining two sets of Gaussian
//! scratch. All taps use global metering, RNG origins, pitch and film light.
use super::{CheckedPreviewFields,DiffusionScatteredFields,Pipeline,TileContext,WgpuBackend};
use crate::gpu_export::{TilePlan,ZOOM_DISPATCH_PIXELS};
use spektrafilm_core::pipeline::DiffusionScattered;
use spektrafilm_model::diffusion::{DownsampleAccumulator,preview_camera};

// No disk windows, padded allocations or borrowed partial fields are
// admitted by the serial budget. Check actual lengths AND capacities before
// allocating a second plane and before publishing a reusable session.
pub(super) fn check_layout(pipe:&Pipeline,[w,h]:[u32;2],fields:&DiffusionScatteredFields,complete:bool)->Option<()> {
    let (a,b)=pipe.gpu_diffusion_plans(w,h);
    for (plan,field) in [(a,fields.camera.as_ref()),(b.filter(|_|complete),fields.enlarger.as_ref())] {
        match (plan,field) {
            (None,None)=>continue,
            (Some(p),Some(f)) if f.d!=0 && p.d==f.d && f.disk.is_none() && f.crop.is_none()
                && f.small_w==w.div_ceil(f.d) && f.small_h==h.div_ceil(f.d)
                && f.small_w==p.small_w && f.small_h==p.small_h
                && f.field.len()==f.small_w as usize*f.small_h as usize*3
                && f.field.capacity()==f.field.len()=>continue,
            _=>return None,
        }
    }
    Some(())
}

// The ordinary RGB tap accepts a raw f32 rectangle. Avoid three scans
// of a multi-megapixel camera Vec per tile by packing only its exact
// bilinear footprint. The global origin and interpolation stay unchanged.
pub(crate) fn camera_window(f:&DiffusionScatteredFields,full:[u32;2],[x,y,w,h]:[u32;4])
    ->Option<Option<DiffusionScatteredFields>> {
    let Some(a)=f.camera.as_ref() else {return Some(None);};
    if a.disk.is_some() || a.crop.is_some()
        || a.field.len()!=(a.small_w as usize).checked_mul(a.small_h as usize)?.checked_mul(3)? {return None;}
    let crop=spektrafilm_gpu::DiffusionScatteredGpu::required_crop(a.small_w,a.small_h,a.d,x,y,w,h)?;
    let [left,top,cw,ch]=crop;
    let n=u64::from(cw)*u64::from(ch);
    if n>super::super::print_grid(full,a.d)?.1 {return None;}
    if n*3>=u64::from(a.small_w)*u64::from(a.small_h) {return Some(None);}
    let len=n as usize*3;
    let mut field=Vec::new();
    field.try_reserve_exact(len).ok()?;
    if field.capacity()!=len {return None;}
    for row in top..top+ch {
        let i=(row as usize*a.small_w as usize+left as usize)*3;
        field.extend_from_slice(a.field.get(i..i+cw as usize*3)?);
    }
    Some(Some(DiffusionScatteredFields{
        camera:Some(DiffusionScattered{disk:None,crop:Some(crop),field,d:a.d,
            small_w:a.small_w,small_h:a.small_h,p_s:a.p_s}),
        highlight_max_raw:f.highlight_max_raw,enlarger:None,
    }))
}

#[allow(clippy::too_many_arguments)]
pub(super) fn build(
    pipe:&Pipeline, front:&super::FrozenPipeline, gpu:&WgpuBackend, full:[u32;2],
    pre:TilePlan, tile:TilePlan, halo:u32, staged:bool, budget:u32, main:u64, resident:bool,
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
    use spektrafilm_core::pipeline::OriginalDiffusion;
    let mode = if resident { OriginalDiffusion::Resident } else { OriginalDiffusion::TiledWithPrint };
    let fields=front.original_camera_fields(full,[pre.width,pre.rows],limit,
        |x,y,a,b|if area(a,b)<=limit {read(x,y,a,b)} else {None},
        &mut check,gpu,|_|{},None,None,mode)?;
    check_layout(pipe,full,&fields,false)?;
    if !check() {return None;}
    let mut camera=CheckedPreviewFields::new(fields,|f|f.camera.as_ref().map(|c|&c.field))?;
    let mut acc=DownsampleAccumulator::new(w as usize,h as usize,plan.d as usize);
    let mut log=staged.then(||crate::wide_preview::Cache::new(budget,main));
    if let Some(cache)=&mut log {cache.set_visible([0,0,w,h]);}
    // Preserve the whole shader's x-within-y order for each box.
    let (step, rows) = if resident && tile.width < w {
        if tile.width < plan.d { (tile.width, 1) } else { (tile.width / plan.d * plan.d, tile.rows) }
    } else { (tile.width, tile.rows) };
    let mut y=0;
    while y<h {
        let y1=y+rows.min(h-y);
        let mut x=0;
        while x<w {
            if !check() {return None;}
            let x1=x+step.min(w-x);
            let tx=x.saturating_sub(halo);
            let ty=y.saturating_sub(halo);
            let tw=x1.saturating_add(halo).min(w)-tx;
            let th=y1.saturating_add(halo).min(h)-ty;
            if area(tw,th)>tile_limit {return None;}
            let context=TileContext {full_width:w,full_height:h,x:tx,y:ty};
            let tap=if let Some(cache)=&mut log {
                let input=cache.region(front,gpu,&camera,full,[tx,ty,tw,th],&mut None,
                    &mut |[x,y,w,h],prior|{drop(prior);read(x,y,w,h)},&mut check)?;
                pipe.tap_print_from_film_log(&input,tw,th,context,gpu,&mut check)?
            } else {
                let input=read(tx,ty,tw,th)?;
                let window=camera_window(&camera,full,[tx,ty,tw,th])?;
                pipe.tap_gpu_resident_tile_f32_controlled(&input,tw,th,context,gpu,Some(window.as_ref().unwrap_or(&camera)),
                    spektrafilm_gpu::ChainStop::PrintLinear,&mut check)?
            };
            if !check() {return None;}
            acc.add_tile_with_rounding(&tap,tx as usize,ty as usize,
                [x as usize,y as usize,x1 as usize,y1 as usize],resident)?;
            x=x1;
        }
        y=y1;
    }
    drop(log);
    if !check() {return None;}
    let small=acc.finish_with_rounding(resident);
    drop(acc);
    let field = if resident {
        spektrafilm_model::diffusion::blur_resident_field(gpu,&small,&plan,&mut check,||{})?
    } else {
        preview_camera::blur(w.max(h),gpu,&small,&plan,&mut check,||{})?
    };
    if !check() {return None;}
    let mut fields=camera.take();
    fields.enlarger=Some(DiffusionScattered{disk:None,field,d:plan.d,small_w:plan.small_w,
        small_h:plan.small_h,p_s:plan.p_s,crop:None});
    Some(fields)
}

#[test]
fn packed_camera_covers_exact_bilinear_neighbours_at_true_edges_and_interior() {
    let full=[2011,1553];
    let (small_w,small_h)=(671,518);
    let camera=DiffusionScattered{disk:None,crop:None,d:3,small_w,small_h,p_s:0.4,
        field:(0..small_w*small_h*3).map(|v|v as f32).collect()};
    let input=DiffusionScatteredFields{camera:Some(camera),highlight_max_raw:Some(11.),enlarger:None};
    let a=input.camera.as_ref().unwrap();
    for r in [[0,0,1,1],[1497,1519,514,34],[1017,77,251,719],[79,17,930,913]] {
        let result=camera_window(&input,full,r).unwrap().unwrap();
        assert!(camera_window(&result,full,r).is_none());
        let packed=result.camera.unwrap();
        let [x,y,w,h]=packed.crop.unwrap();
        assert_eq!(result.highlight_max_raw,input.highlight_max_raw);
        assert_eq!(packed.p_s,a.p_s);
        assert_eq!(packed.field.len(),(w*h*3) as usize);
        for (i,row) in packed.field.chunks_exact(w as usize*3).enumerate() {
            let k=((i+y as usize)*small_w as usize+x as usize)*3;
            assert_eq!(row,&a.field[k..k+row.len()]);
        }
    }
    assert!(camera_window(&input,full,[0,0,2011,1553]).is_none());
}
