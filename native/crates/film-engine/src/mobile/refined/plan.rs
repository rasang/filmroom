//! Repartition only an already-admitted tile. Account for the actual clipped
//! border at the image edges, keeping the same spatial support on every core.
use crate::{adreno::BAND_BYTES_PER_PIXEL, gpu_export::TilePlan};

#[derive(Clone, Copy, Debug)]
pub(super) struct Layout {
    pub tile: TilePlan,
    pub count: usize,
    pub expanded_pixels: u64,
}

fn extent(length: u32, step: u32, halo: u32) -> (u32, u64) {
    let mut peak = 0;
    let mut sum = 0;
    for start in (0..length).step_by(step as usize) {
        let len = (start + step).saturating_add(halo).min(length) - start.saturating_sub(halo);
        peak = peak.max(len);
        sum += u64::from(len);
    }
    (peak, sum)
}

impl Layout {
    pub fn choose(base: TilePlan, width: u32, height: u32, halo: u32, balance: bool) -> Self {
        let limit = u64::from(base.expanded_width) * u64::from(base.expanded_rows);
        let fixed = base.estimated_bytes - limit * BAND_BYTES_PER_PIXEL;
        let candidate = |w: u32, h: u32| {
            let (ew, total_w) = extent(width, w, halo);
            let (eh, total_h) = extent(height, h, halo);
            let peak = u64::from(ew) * u64::from(eh);
            Self {
                tile: TilePlan {
                    width: w, rows: h, expanded_width: ew, expanded_rows: eh,
                    estimated_bytes: fixed + peak * BAND_BYTES_PER_PIXEL,
                    whole: w == width && h == height,
                },
                count: (width.div_ceil(w) * height.div_ceil(h)) as usize,
                expanded_pixels: total_w * total_h,
            }
        };
        let mut best = candidate(base.width, base.rows);
        if !balance || base.whole { return best; }
        // Retain the existing plan for extreme grids. Optional rebalancing
        // must never increase the number of tiles or total expanded work.
        for nx in 1..=width.min(16) {
            let w = width.div_ceil(nx);
            if w > 1024 && w != width { continue; }
            for ny in 1..=height.min(16) {
                let h = height.div_ceil(ny);
                if h > 1024 && h != height { continue; }
                let next = candidate(w, h);
                if next.tile.estimated_bytes <= base.estimated_bytes
                    && next.count <= best.count && next.expanded_pixels <= best.expanded_pixels
                    && (next.expanded_pixels, next.count, next.tile.estimated_bytes)
                        < (best.expanded_pixels, best.count, best.tile.estimated_bytes)
                { best = next; }
            }
        }
        best
    }
}


/// tile_plan limits interior jobs to 1024 on each axis and searches by row.
/// On a portrait grid a wide clipped border can leave an extra row of tiles.
/// Try its transposed *plan* under the identical limits, without transposing
/// the data, changing the field prepass, or rotating any image coordinates.
fn zoom_alternative(
    original: Layout, width: u32, height: u32, halo: u32, budget: u32,
    binding: u64, reserved: u64,
) -> Option<Layout> {
    if original.count < 2 { return None; }
    let planner=if super::extended_budget(budget) {crate::gpu_export::zoom_tile_plan}
        else {crate::gpu_export::tile_plan};
    let base = planner(height, width, halo, budget, binding, reserved).ok()?;
    let mut alt = Layout::choose(base, height, width, halo, true);
    if alt.count >= original.count || alt.expanded_pixels > original.expanded_pixels {
        return None;
    }
    let t = &mut alt.tile;
    std::mem::swap(&mut t.width, &mut t.rows);
    std::mem::swap(&mut t.expanded_width, &mut t.expanded_rows);
    Some(alt)
}

/// The two scanner planes (24 B/px) are tile-local during the main pass.
/// Prepay their largest possible footprint, then charge the actual clipped
/// footprint in Stages::new. Round up so the 272 B/px planner cannot admit
/// even a single pixel whose extra 24 B are missing from the reservation.
fn zoom_scanner_pixels(full:u64,reserved:u64,budget:u64)->Option<u64> {
    let resident=reserved.checked_sub(24*full)?;
    let bytes=budget.checked_sub(super::MEMORY_FIXED_ESTIMATE_BYTES)?.checked_sub(resident)?;
    Some(full.min(crate::gpu_export::ZOOM_DISPATCH_PIXELS).min(bytes.div_ceil(BAND_BYTES_PER_PIXEL+24)))
}


/// The camera field stays whole on the host. The GPU and upload staging each
/// hold only the current bilinear footprint. Use the exact same rectangles
/// and clamping as the shader upload, after the grids have been fixed.
#[derive(Clone, Copy, Debug)]
struct CameraUpload {
    grid: [u32; 3],
    saved: u64,
}

impl CameraUpload {
    fn for_layout(grid: [u32; 3], width:u32, height:u32, halo:u32, layout:&Layout) -> Option<Self> {
        let [sw,sh,d]=grid;
        if layout.count>256 || d==0 || sw!=width.div_ceil(d) || sh!=height.div_ceil(d) { return None; }
        let mut largest=0;
        let tile=layout.tile;
        for y in (0..height).step_by(tile.rows as usize) {
            for x in (0..width).step_by(tile.width as usize) {
                let left=x.saturating_sub(halo);
                let top=y.saturating_sub(halo);
                let w=(x+tile.width).saturating_add(halo).min(width)-left;
                let h=(y+tile.rows).saturating_add(halo).min(height)-top;
                let crop=spektrafilm_gpu::DiffusionScatteredGpu::required_crop(sw,sh,d,left,top,w,h)?;
                largest=largest.max(u64::from(crop[2])*u64::from(crop[3]));
            }
        }
        let unused=(u64::from(sw)*u64::from(sh)).checked_sub(largest)?;
        Some(Self{grid,saved:unused.checked_mul(24)?})
    }

    fn matches(self, field:&spektrafilm_core::pipeline::DiffusionScattered)->bool {
        field.disk.is_none() && field.crop.is_none() &&
            [field.small_w,field.small_h,field.d]==self.grid &&
            field.field.len() as u64==u64::from(self.grid[0])*u64::from(self.grid[1])*3
    }
}

/// The prepass owns construction buffers. Only the finished fields survive
/// into the bounded tile loop. The two scanner RGB planes are tile-local.
/// The output copy for repeated brightness edits is made after the last
/// fence and after all tile scratch is retired.
pub(super) struct Stages {
    pub halo: u32,
    pub pointwise: bool,
    /// ABI 5 runs pointwise Front then the bounded wide FilmLog pass
    /// before allocating the output. Only the suffix sees `self.halo`.
    pub film_log_peak: Option<u64>,
    pub prepass: Layout,
    pub main: Layout,
    pub prepass_fields: u64,
    pub prepass_frame_reserve_bytes: Option<u64>,
    pub main_fields: u64,
    camera_upload: Option<CameraUpload>,
    pub main_base: u64,
    // Required passive space for a negative on the original grid, or None
    // if the original active budget could not support density capture.
    pub original_negative: Option<u64>,
    pub finish_base: u64,
}

impl Stages {
    pub fn new(pipe: &super::Pipeline, width:u32, height:u32, halo:u32,
        params:&super::MobileParams, binding:u64, external:u64) -> super::Result<Self> {
        let stages=Self::build(pipe,width,height,halo,params,binding,external)?;
        // Extreme low-memory grids can fit by admitting hundreds of
        // thousands of tiny GPU jobs. Reject only after all alternatives
        // (including the pointwise path) have had a chance to fit.
        if params.memory_budget_mi_b<512 && width.max(height)<=2048
            && stages.prepass.count.max(stages.main.count)>256 && crate::preview_experiment::hd() {
            return Err(super::error("MEMORY_BUDGET_TOO_SMALL"));
        }
        Ok(stages)
    }

    fn build(pipe: &super::Pipeline, width:u32, height:u32, halo:u32,
        params:&super::MobileParams, binding:u64, external:u64) -> super::Result<Self> {
        use spektrafilm_core::pipeline::DiffusionScatteredFields;
        let budget_err=||super::error("MEMORY_BUDGET_TOO_SMALL");
        let outside=super::outside_bytes(width,height,external)?;
        let metadata=std::mem::size_of::<DiffusionScatteredFields>() as u64;
        let prepass_fields=pipe.gpu_preview_diffusion_working_bytes(width,height)
            .and_then(|v|v.checked_add(metadata)).ok_or_else(budget_err)?;
        let main_fields=pipe.gpu_diffusion_retained_bytes(width,height)
            .and_then(|v|v.checked_add(metadata)).ok_or_else(budget_err)?;
        if main_fields>prepass_fields {return Err(budget_err());}
        let hd=params.zoom_refinement_edge==Some(super::ZOOM_MAX_EDGE) && params.memory_budget_mi_b>512;
        let planner=if hd {
            crate::gpu_export::zoom_tile_plan
        } else { crate::gpu_export::tile_plan };
        let tile=|reserved:u64|planner(width,height,halo,params.memory_budget_mi_b,binding,reserved)
            .map_err(|e|if e.code=="GPU_MEMORY_BUDGET"{budget_err()}else{e});
        // Front and PrintLinear stop before scanner blur and unsharp.
        // The two scanner planes are allocated only for ChainStop::Full.
        // Keep native input, output, conversion and every external buffer.
        // Legacy callers only deducted scanner planes for dual diffusion.
        let full=u64::from(width)*u64::from(height);
        let (camera,enlarger)=pipe.gpu_diffusion_plans(width,height);
        if width.max(height)<=super::MAX_EDGE && binding < 768*768*12
            && pipe.gpu_bounded_camera(width,height) {return Err(budget_err());}
        // Only consider a full FilmLog split on the settled 1536 route
        // when the optical footprint is exceptionally wide. Never move
        // narrow previews, QUICK or dual diffusion onto the extra pass.
        let heavy_refined=crate::preview_experiment::hd() && params.zoom_refinement_edge.is_none()
            && width.max(height)<=super::MAX_EDGE && halo>=300 && params.memory_budget_mi_b<=512;
        let can_split = heavy_refined || params.zoom_refinement_edge==Some(2048)
            || (hd && params.zoom_staged_budget_abi==Some(1));
        if can_split && full>crate::gpu_export::ZOOM_DISPATCH_PIXELS && enlarger.is_none()
            && !pipe.params.gpu_render_mode.is_reference() {
            let pitch=pipe.params.camera.pixel_size_um_override.unwrap_or_else(||
                spektrafilm_core::stages::filming::pixel_size_um(
                    pipe.params.camera.film_format_mm,width,height));
            let (prefix,suffix)=pipe.gpu_preview_split_halos(pitch);
            let exact=prefix.saturating_add(suffix).saturating_sub(2)==halo;
            let heavy=halo>=250 || (halo>=200 && pipe.gpu_physical_components(width,height).is_some());
            let separate=exact && heavy && suffix<halo && binding>=12<<20
                && crate::wide_preview::supported(pipe,[width,height]);
            // Even a smaller PSF can exceed the remaining tile budget
            // when the camera field changes from d=3 to d=2 or d=1.
            // A near-square 2048 frame can leave less than one 512²
            // dispatch for Front even on d=3. Don't pay for a halo there.
            let legacy_front=outside-if hd {24*full} else {0};
            let constrained=legacy_front.saturating_add(super::MEMORY_FIXED_ESTIMATE_BYTES)
                .saturating_add(prepass_fields).saturating_add(512*512*BAND_BYTES_PER_PIXEL)
                >u64::from(params.memory_budget_mi_b)<<20;
            let large_front=exact && camera.is_some() && prepass_fields>=64<<20 &&
                (constrained || halo>=160 || pipe.gpu_bounded_camera(width,height));
            // At 2048 a near-square image may leave too little room
            // for even a 6x6 grid, including with a small or absent
            // field. Use the same admission test on the Android side.
            // Change the frame lifetimes, never the main optical radius.
            let span=|n:u32|u64::from(n.div_ceil(6).saturating_add(halo.saturating_mul(2)).min(n));
            let fragmented=exact && !hd &&
                outside.saturating_add(super::MEMORY_FIXED_ESTIMATE_BYTES)
                    .saturating_add(prepass_fields)
                    .saturating_add(span(width)*span(height)*BAND_BYTES_PER_PIXEL)
                    >u64::from(params.memory_budget_mi_b)<<20;
            let pointwise=|radius,log|Self::pointwise(width,height,radius,log,
                params.memory_budget_mi_b,binding,external,prepass_fields,main_fields);
            if separate && let Some(split)=pointwise(suffix,true) {
                return Ok(split);
            }
            // A large field and a full-frame log may not coexist. Keep
            // every optical tap in the main pass when only Front can split.
            if !heavy_refined && (large_front || fragmented) && let Some(front)=pointwise(halo,false) {return Ok(front);}
        }
        let dual=camera.is_some() && enlarger.is_some();
        let scanner_free=dual || (hd && params.zoom_staged_budget_abi==Some(1));
        let prepass_outside=if scanner_free {
            outside.checked_sub(24*full).ok_or_else(budget_err)?
        } else {outside};
        let prepass_frame_reserve_bytes=scanner_free.then_some(prepass_outside-external);
        let budget=u64::from(params.memory_budget_mi_b)<<20;
        let charge=prepass_outside.checked_add(prepass_fields).ok_or_else(budget_err)?;
        // Ordinary plans have no per-dispatch pixel ceiling. Impose the
        // same one-megapixel bound as zoom on the newly enlarged prepass
        // without counting withheld space as actual live allocations.
        let ceiling=super::MEMORY_FIXED_ESTIMATE_BYTES
            +crate::gpu_export::ZOOM_DISPATCH_PIXELS*BAND_BYTES_PER_PIXEL;
        let reserve=if scanner_free {charge.max(budget.saturating_sub(ceiling))} else {charge};
        let mut initial=tile(reserve)?;
        initial.estimated_bytes-=reserve-charge;
        // This is the charged prepass grid, independent of the main pass.
        // Pointwise camera work can regroup complete boxes under its limit.
        // Each box and every spatial pass preserve their reduction order.
        let prepass=Layout::choose(initial,width,height,halo,params.zoom_refinement_edge.is_none());
        let reserved=outside.checked_add(main_fields).ok_or_else(budget_err)?;
        let scanner_pixels=if hd {zoom_scanner_pixels(full,reserved,budget).ok_or_else(budget_err)?}
            else {full};
        let reserved=reserved.checked_sub(24*(full-scanner_pixels)).ok_or_else(budget_err)?;
        let later=if !hd && !scanner_free && prepass_fields==main_fields {initial} else {tile(reserved)?};
        let original=Layout::choose(later,width,height,halo,true);
        let zoom=params.zoom_refinement_edge==Some(2048);
        let camera_grid=if (zoom || hd) && main_fields>metadata {
            match (camera,enlarger) {
                (Some(c),None)=>Some([c.small_w,c.small_h,c.d]),
                _=>None,
            }
        } else {None};
        let account=|main:&Layout| {
            let expanded=u64::from(main.tile.expanded_width)*u64::from(main.tile.expanded_rows);
            let upload=camera_grid.and_then(|grid|CameraUpload::for_layout(grid,width,height,halo,main));
            let saved=upload.map_or(0,|c|c.saved);
            let unused=24*scanner_pixels.checked_sub(expanded)?;
            let base=main.tile.estimated_bytes.checked_sub(unused)?.checked_sub(saved)?;
            Some((base,upload,main_fields.checked_sub(saved)?))
        };
        let mut main=original;
        let mut charges=account(&main).ok_or_else(budget_err)?;
        let old_bytes=original.expanded_pixels*12;
        let original_negative=(original.count<=256 && charges.0+old_bytes+super::cache::OVERHEAD<=budget)
            .then_some(old_bytes);
        // Require room for the complete post-grain planes even when the
        // current call did not obtain a lease. Never trade a warm negative
        // or linear replay for fewer cold tiles.
        if zoom || hd {
            if let Some(alt)=zoom_alternative(original,width,height,halo,params.memory_budget_mi_b,binding,reserved) {
                if let Some(candidate)=account(&alt).filter(|c|hd || c.0+alt.expanded_pixels*12+super::cache::OVERHEAD<=budget) {
                    main=alt;
                    charges=candidate;
                }
            }
        }
        let (main_base,camera_upload,main_fields)=charges;
        let finish_base=super::MEMORY_FIXED_ESTIMATE_BYTES+outside;
        // Never let an intermediate budget turn a barely fitting halo into
        // a long tail of tiny jobs. Reject at the probe, before decoding.
        if hd && params.memory_budget_mi_b<768 && [prepass,main].iter()
            .any(|g|g.count>64 || g.expanded_pixels>5*full) {return Err(budget_err());}
        Ok(Self{halo,pointwise:false,film_log_peak:None,prepass,main,prepass_fields,prepass_frame_reserve_bytes,
            main_fields,main_base,finish_base,camera_upload,original_negative})
    }

    /// Independent lifetimes. The FilmLog scratch includes every internal
    /// GPU tile, but not the full RGB input, host log, or optical fields.
    /// Keep the full camera upload charged even when its actual crop is small.
    /// Only the suffix holds input, FilmLog and output simultaneously.
    #[allow(clippy::too_many_arguments)]
    fn pointwise(width:u32, height:u32, suffix:u32, separate:bool, mib:u32, binding:u64, external:u64,
        prepass_fields:u64, main_fields:u64) -> Option<Self> {
        use crate::gpu_export::ZOOM_DISPATCH_PIXELS;
        let full=u64::from(width)*u64::from(height);
        let budget=u64::from(mib)<<20;
        let fixed=super::MEMORY_FIXED_ESTIMATE_BYTES;
        // Input only during Front. Output allocation is deferred until
        // all construction and optional FilmLog scratch has been retired.
        let front=external.checked_add(12*full)?;
        let log_peak=if separate {Some(fixed.checked_add(front)?.checked_add(12*full)?.checked_add(main_fields)?
            .checked_add(crate::wide_preview::WORK_BYTES)?)} else {None};
        let finish_base=fixed.checked_add(external)?.checked_add(60*full)?;
        if log_peak.unwrap_or(0).max(finish_base)>budget {return None;}
        let layout=|halo:u32,charge:u64| {
            // The ordinary tile planner enforces memory/binding but does
            // not know the interactive 1 MP ceiling. Apply it to both grids.
            let reserve=charge.max(budget.saturating_sub(fixed+ZOOM_DISPATCH_PIXELS*BAND_BYTES_PER_PIXEL));
            let planner=if super::extended_budget(mib) {crate::gpu_export::zoom_tile_plan}
                else {crate::gpu_export::tile_plan};
            let tile=planner(width,height,halo,mib,binding,reserve).ok()?;
            let grid=Layout::choose(tile,width,height,halo,true);
            let mut grid=zoom_alternative(grid,width,height,halo,mib,binding,reserve).unwrap_or(grid);
            grid.tile.estimated_bytes-=reserve-charge;
            (u64::from(grid.tile.expanded_width)*u64::from(grid.tile.expanded_rows)
                <=ZOOM_DISPATCH_PIXELS).then_some(grid)
        };
        // Maximum and camera scatter taps are pointwise. The complete
        // spatial support is applied exactly once by the subsequent prefix.
        let prepass=layout(0,front.checked_add(prepass_fields)?)?;
        // The JNI bitmap path owns or borrows exactly one native RGB
        // input. Charge it even for a borrowed buffer. Conversion cannot
        // start until scope.finish() and drop(log) have both completed.
        let resident=external.checked_add(if separate {36*full}else{24*full})?.checked_add(main_fields)?;
        let scanner=zoom_scanner_pixels(full,resident.checked_add(24*full)?,budget)?;
        let main=layout(suffix,resident.checked_add(24*scanner)?)?;
        let expanded=u64::from(main.tile.expanded_width)*u64::from(main.tile.expanded_rows);
        let main_base=main.tile.estimated_bytes.checked_sub(24*scanner.checked_sub(expanded)?)?;
        if mib>512 && mib<768 && [prepass,main].iter()
            .any(|g|g.count>64 || g.expanded_pixels>5*full) {return None;}
        Some(Self{halo:suffix,pointwise:true,film_log_peak:log_peak,prepass,main,prepass_fields,
            prepass_frame_reserve_bytes:Some(12*full),main_fields,camera_upload:None,
            main_base,original_negative:None,finish_base})
    }

    pub fn fields_fit(&self,fields:&spektrafilm_core::pipeline::DiffusionScatteredFields,psf:u64)->bool {
        // retained_working_bytes includes actual host capacity, not just length.
        // A density replay has no active field. Its retained host surface is
        // already covered by the plan and by the final passive charge.
        let saved=match (self.camera_upload,fields.camera.as_ref()) {
            (Some(upload),Some(camera)) if fields.enlarger.is_none() && upload.matches(camera)=>upload.saved,
            (Some(_),Some(_))=>return false,
            _=>0,
        };
        fields.retained_working_bytes().and_then(|n|n.checked_add(psf))
            .and_then(|n|n.checked_sub(saved)).is_some_and(|n|n<=self.main_fields)
    }

    pub fn peak(&self,ticket:&super::cache::Ticket)->u64 {
        let overhead=if ticket.reserve==0{0}else{super::cache::OVERHEAD};
        self.prepass.tile.estimated_bytes
            .max(self.film_log_peak.unwrap_or(0))
            .max(self.main_base+ticket.negative_bytes+overhead)
            .max(self.finish_base+ticket.reserve)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{gpu_export::tile_plan, mobile::MEMORY_FIXED_ESTIMATE_BYTES};
    use crate::mobile::MobileParams;
    use spektrafilm_core::pipeline::Pipeline;

    fn zoom_fixture(stock:&str,mm:f64,edge:u32,spectral:bool)->(MobileParams,Pipeline) {
        use spektrafilm_core::profile::load_profile_by_name;
        let mut p=MobileParams::default();
        p.film_stock=stock.into();
        if stock=="kodak_trix" {
            p.paper_stock="kodak_2302".into();
            p.output_route="direct".into();
        } else if stock=="cinestill_800t" {p.paper_stock="kodak_2383".into();}
        p.film_format_mm=mm;
        p.diffusion_filter="black_pro_mist".into();
        p.zoom_refinement_edge=(edge>1536).then_some(edge);
        p.memory_budget_mi_b=if edge==3072 {768}else{512};
        p.zoom_staged_budget_abi=(edge==3072).then_some(1);
        p.validate().unwrap();
        let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let film=load_profile_by_name(&data,stock).unwrap();
        let paper=load_profile_by_name(&data,&p.paper_stock).unwrap();
        let mut runtime=p.preview_runtime_for_film(&film);
        runtime.camera.pixel_size_um_override=Some(mm as f32*1000./edge as f32);
        let pipe=if spectral {Pipeline::new_with_spectral(film,paper,runtime,&data).unwrap()}
            else {Pipeline::new(film,paper,runtime)};
        (p,pipe)
    }

    #[test]
    fn inset_refined_frame_keeps_the_wide_optical_path_and_respects_its_input_floor() {
        let (p,pipe)=zoom_fixture("cinestill_800t",8.,1535,false);
        let halo=pipe.gpu_preview_halo_pixels(pipe.params.camera.pixel_size_um_override.unwrap());
        assert!(halo>=300);
        let full=1535u64*1535;
        let plan=Stages::new(&pipe,1535,1535,halo,&p,128<<20,16*full).unwrap();
        assert!(plan.pointwise && plan.film_log_peak.is_some() && plan.halo<halo);
        assert!(plan.peak(&super::super::cache::Ticket::default())<=512<<20);
        let small=Stages::new(&pipe,1024,1024,halo,&p,128<<20,16*1024*1024);
        assert!(small.is_err() || !small.unwrap().pointwise);
        let (p,pipe)=zoom_fixture("cinestill_800t",120.,1536,false);
        let pipe=pipe.with_refined_camera_tiles(true);
        assert!(pipe.gpu_bounded_camera(1536,1152));
        let halo=pipe.gpu_preview_halo_pixels(pipe.params.camera.pixel_size_um_override.unwrap());
        assert!(Stages::new(&pipe,1536,1152,halo,&p,768*768*12-1,16*1536*1152).is_err());
    }

    #[test]
    fn wide_zoom_replaces_overlapping_front_taps_and_charges_every_phase() {
        const MIB:u64=1<<20;
        for (stock,mm) in [("cinestill_800t",35.),("cinestill_800t",50.),("kodak_trix",8.)] {
            for edge in [2048,3072] {
                let (p,pipe)=zoom_fixture(stock,mm,edge,false);
                let pitch=pipe.params.camera.pixel_size_um_override.unwrap();
                let halo=pipe.gpu_preview_halo_pixels(pitch);
                let (_,suffix)=pipe.gpu_preview_split_halos(pitch);
                for (w,h) in [(edge*3/4,edge),(edge,edge*3/4)] {
                    let full=u64::from(w)*u64::from(h);
                    let st=Stages::new(&pipe,w,h,halo,&p,128*MIB,16*full).unwrap();
                    assert!(st.pointwise && st.halo==suffix && st.halo<halo);
                    assert_eq!(st.prepass.expanded_pixels,full);
                    let base=MEMORY_FIXED_ESTIMATE_BYTES+52*full;
                    assert_eq!(st.film_log_peak,Some(base-12*full+st.main_fields+224*MIB));
                    let pixels=|g:Layout|u64::from(g.tile.expanded_width)*u64::from(g.tile.expanded_rows);
                    assert!(pixels(st.prepass).max(pixels(st.main))<=crate::gpu_export::ZOOM_DISPATCH_PIXELS);
                    assert_eq!(st.prepass_frame_reserve_bytes,Some(12*full));
                    assert_eq!(st.prepass.tile.estimated_bytes,base-24*full+st.prepass_fields+272*pixels(st.prepass));
                    assert_eq!(st.main_base,base+st.main_fields+296*pixels(st.main));
                    assert_eq!(st.finish_base,base+24*full);
                    let peak=st.peak(&super::super::cache::Ticket::default());
                    assert!(peak<=u64::from(p.memory_budget_mi_b)*MIB);
                    assert!(st.original_negative.is_none());
                    if edge==2048 && mm!=50. {
                        let old=tile_plan(w,h,halo,512,128*MIB,76*full+st.main_fields).unwrap();
                        let old=Layout::choose(old,w,h,halo,true);
                        assert!(st.main.count<old.count && st.main.expanded_pixels<old.expanded_pixels);
                    }
                    eprintln!("wide {stock} {mm}mm {w}x{h} halo={halo}->{suffix} front={} suffix={} peak={peak}",
                        st.prepass.count,st.main.count);
                }
            }
        }
    }

    #[test]
    fn square_zoom_bounds_front_and_keeps_the_whole_psf_if_a_log_will_not_fit() {
        for (stock,mm) in [("cinestill_800t",35.),("cinestill_800t",50.),
            ("cinestill_800t",8.),("kodak_trix",8.),("kodak_portra_400",35.),
            ("kodak_portra_400",72.),("kodak_portra_400",120.)] {
            for edge in [2048,3072] {
                let (mut p,pipe)=zoom_fixture(stock,mm,edge,false);
                if edge==3072 {p.memory_budget_mi_b=1024;}
                let full=u64::from(edge)*u64::from(edge);
                let budget=u64::from(p.memory_budget_mi_b)<<20;
                let pitch=pipe.params.camera.pixel_size_um_override.unwrap();
                let halo=pipe.gpu_preview_halo_pixels(pitch);
                let st=Stages::new(&pipe,edge,edge,halo,&p,128<<20,16*full)
                    .unwrap_or_else(|e|panic!("{stock} {mm}mm {edge}² halo={halo}: {e:?}"));
                let peak=st.peak(&super::super::cache::Ticket::default());
                assert!(peak<=budget);
                assert_eq!(st.halo,if st.film_log_peak.is_some() {
                    pipe.gpu_preview_split_halos(pitch).1
                } else {halo});
                if edge==2048 {
                    assert!(st.pointwise,"{stock} {mm}mm {edge}²");
                    assert_eq!(st.prepass_frame_reserve_bytes,Some(12*full));
                    assert_eq!(st.prepass.expanded_pixels,full);
                    if stock=="cinestill_800t" && mm==50. {
                        assert!(st.film_log_peak.is_none());
                        assert!(MEMORY_FIXED_ESTIMATE_BYTES+40*full+st.main_fields+
                            crate::wide_preview::WORK_BYTES>budget);
                    }
                }
                eprintln!("square {stock} {mm}mm {edge}² halo={halo}->{} front={} main={} peak={peak}",
                    st.halo,st.prepass.count,st.main.count);
            }
        }
    }

    #[test]
    fn square_2048_small_or_absent_fields_do_not_fragment_the_grid() {
        use spektrafilm_core::profile::load_profile_by_name;
        let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let (w,h)=(2048,2048);
        let full=u64::from(w)*u64::from(h);
        for (paper,filter) in [("kodak_portra_endura","off"),("none","off"),
            ("none","black_pro_mist"),("kodak_portra_endura","black_pro_mist")] {
            let mut p=MobileParams::default();
            p.paper_stock=paper.into();
            p.diffusion_filter=filter.into();
            if paper=="none" { p.print_diffusion_filter="black_pro_mist".into(); }
            p.memory_budget_mi_b=512;
            p.zoom_refinement_edge=Some(2048);
            p.film_format_mm=24.;
            p.validate().unwrap();
            let film=load_profile_by_name(&data,&p.film_stock).unwrap();
            let sheet=load_profile_by_name(&data,paper).unwrap();
            let mut runtime=p.preview_runtime_for_film(&film);
            let pitch=24000./2048.;
            runtime.camera.pixel_size_um_override=Some(pitch);
            let pipe=Pipeline::new_with_spectral(film,sheet,runtime,&data).unwrap();
            let halo=pipe.gpu_preview_halo_pixels(pitch);
            assert!((158..250).contains(&halo),"{paper} {filter} {halo}");
            let (camera,print)=pipe.gpu_diffusion_plans(w,h);
            assert_eq!(camera.is_some(),filter!="off");
            assert!(print.is_none());
            let st=Stages::new(&pipe,w,h,halo,&p,128<<20,16*full).unwrap();
            assert!(st.pointwise && st.film_log_peak.is_none());
            assert_eq!(st.halo,halo);
            assert!(st.prepass_fields<64<<20);
            assert_eq!(st.prepass.expanded_pixels,full);
            assert!(st.prepass.count<=8 && st.main.count<=36);
            let old=tile_plan(w,h,halo,512,128<<20,76*full+st.main_fields).unwrap();
            assert!(st.main.count<Layout::choose(old,w,h,halo,true).count);
            assert!(st.peak(&super::super::cache::Ticket::default())<=512<<20);
            if filter=="off" {
                let ordinary=Stages::new(&pipe,1536,2048,halo,&p,128<<20,16*1536*2048).unwrap();
                assert!(!ordinary.pointwise);
            }
        }
    }

    #[test]
    fn two_pixel_camera_boxes_do_not_force_hundreds_of_front_jobs() {
        // At d=2 the legacy field allowance leaves ~44 MiB for a full
        // optical tile. The Front taps themselves have zero spatial halo.
        let (p,pipe)=zoom_fixture("cinestill_800t",72.,2048,false);
        let halo=pipe.gpu_preview_halo_pixels(pipe.params.camera.pixel_size_um_override.unwrap());
        for (w,h) in [(1536,2048),(2048,1536)] {
            let full=u64::from(w)*u64::from(h);
            assert_eq!(pipe.gpu_diffusion_plans(w,h).0.unwrap().d,2);
            let st=Stages::new(&pipe,w,h,halo,&p,128<<20,16*full).unwrap();
            assert!(st.pointwise && st.film_log_peak.is_none());
            assert_eq!(st.halo,halo);
            assert_eq!(st.prepass.expanded_pixels,full);
            assert!(st.prepass.count<=8 && st.main.count<=20);
            let main=st.main.tile;
            assert_eq!(st.main_base,MEMORY_FIXED_ESTIMATE_BYTES+40*full+st.main_fields+
                296*u64::from(main.expanded_width)*u64::from(main.expanded_rows));
        }
    }

    #[test]
    fn wide_zoom_respects_front_binding_and_excludes_unrelated_routes() {
        for (stock,mm,edge) in [("cinestill_800t",35.,1536),("kodak_portra_400",35.,2048),
            ("kodak_portra_400",35.,3072),("kodak_portra_400",120.,2048),("kodak_portra_400",120.,3072)] {
            let (p,pipe)=zoom_fixture(stock,mm,edge,false);
            let halo=pipe.gpu_preview_halo_pixels(pipe.params.camera.pixel_size_um_override.unwrap());
            let (w,h)=(edge*3/4,edge);
            let full=u64::from(w)*u64::from(h);
            let st=Stages::new(&pipe,w,h,halo,&p,128<<20,16*full).unwrap();
            assert!(st.film_log_peak.is_none());
            assert_eq!(st.pointwise,mm==120.);
            assert_eq!(st.halo,halo);
            assert!(st.peak(&super::super::cache::Ticket::default())<=u64::from(p.memory_budget_mi_b)<<20);
            if st.pointwise {
                assert_eq!(st.prepass.expanded_pixels,full);
                assert_eq!(st.prepass_frame_reserve_bytes,Some(full*12));
                assert!(st.prepass_fields>=128<<20);
            }
        }
        let (p,pipe)=zoom_fixture("cinestill_800t",35.,2048,false);
        let halo=pipe.gpu_preview_halo_pixels(pipe.params.camera.pixel_size_um_override.unwrap());
        assert!(Stages::new(&pipe,1536,2048,halo,&p,1024,16*1536*2048).is_err());
        assert!(Stages::new(&pipe,1536,2048,halo,&p,128<<20,u64::MAX).is_err());
    }

    #[test]
    #[ignore="requires serialized real Vulkan execution window"]
    fn real_gpu_wide_zoom_prefix_and_suffix_match_unsplit_preview() {
        use spektrafilm_core::pipeline::{TileContext,TileCore};
        use spektrafilm_gpu::{PreviewSource,wgpu_backend::WgpuBackend};
        let gpu=WgpuBackend::new().expect("Vulkan required");
        // A partial source box and an interior prefix seam at x=512.
        let (w,h)=(553u32,139u32);
        let input:Vec<f32>=(0..w*h*3).map(|i|
            if i%337==0 {2.0} else {0.02+((i*13+i/(3*w)*7)%251) as f32/300.}
        ).collect();
        for (film,mm) in [("cinestill_800t",35.),("kodak_trix",8.)] {
            let (_,pipe)=zoom_fixture(film,mm,3072,true);
            let fields=pipe.diffusion_scattered_fields_gpu_preview_bounded([w,h],[w,h],
                u64::from(w)*u64::from(h),|x,y,tw,th|{
                    let mut rect=Vec::new();
                    for row in y..y+th {
                        let off=((row*w+x)*3) as usize;
                        rect.extend_from_slice(&input[off..off+tw as usize*3]);
                    }
                    Some(rect)
                },||true,&gpu).unwrap();
            let mut original=vec![0.;input.len()];
            let source=PreviewSource::new(&input,w,h).unwrap();
            let source=source.with_camera_field(&fields.camera.as_ref().unwrap().field).unwrap();
            let entire=[0,0,w,h];
            let mut tile=source.tile(entire,entire,&mut original).unwrap();
            pipe.process_gpu_preview_into(&mut tile,&gpu,Some(&fields),||true).unwrap();
            let log=crate::wide_preview::film_log(&pipe,&gpu,&fields,[w,h],&input,&mut ||true).unwrap();
            // Independently render the complete export prefix. Checking
            // the unclamped FilmLog catches errors hidden by paper or scan.
            let reference=pipe.clone().with_export_optics().tap_export_log_core(
                &input,w,h,TileContext{full_width:w,full_height:h,x:0,y:0},
                TileCore{x:0,y:0,width:w,height:h},&gpu,Some(&fields),||true).unwrap();
            assert_eq!(log.len(),reference.data.len());
            let differences=||reference.data.iter().zip(&log).map(|(a,b)|(*a as f32-*b).abs());
            let log_peak=differences().fold(0f32,f32::max);
            let log_mean=differences().map(f64::from).sum::<f64>()/log.len() as f64;
            eprintln!("wide preview vs export FilmLog {film} {mm}mm max={log_peak} mean={log_mean}");
            assert!(log_mean<0.00002 && log_peak<0.002);
            let source=PreviewSource::new(&log,w,h).unwrap();
            let mut staged=vec![0.;input.len()];
            let scope=gpu.preview_tile_scope(2,0,None);
            let halo=pipe.gpu_preview_split_halos(pipe.params.camera.pixel_size_um_override.unwrap()).1;
            for core in [[0,0,277,h],[277,0,w-277,h]] {
                let left=core[0].saturating_sub(halo);
                let right=(core[0]+core[2]+halo).min(w);
                let mut tile=source.tile([left,0,right-left,h],core,&mut staged).unwrap();
                pipe.process_gpu_preview_from_log_into(&mut tile,&gpu,None,||true).unwrap();
            }
            assert!(scope.finish().is_none());
            let peak=original.iter().zip(&staged).map(|(a,b)|(a-b).abs()).fold(0f32,f32::max);
            let mean=original.iter().zip(&staged).map(|(a,b)|(a-b).abs() as f64).sum::<f64>()/input.len() as f64;
            eprintln!("wide preview {film} {mm}mm max={peak} mean={mean}");
            assert!(gpu.is_healthy() && mean<0.00002 && peak<0.002);
        }
    }

    fn dual_zoom() -> (crate::mobile::MobileParams, spektrafilm_core::pipeline::Pipeline) {
        use crate::mobile::{MobileParams, PreImaging};
        use spektrafilm_core::{pipeline::Pipeline, profile::load_profile_by_name};
        let mut p=MobileParams::default();
        p.memory_budget_mi_b=512;
        p.zoom_refinement_edge=Some(2048);
        p.pre_imaging=Some(PreImaging {
            version:1, frame_width:2048, frame_height:1365, photo_width:1800, photo_height:1200,
            metering_width:6000, metering_height:4000, metering_path:None,
        });
        p.highlight_boost_ev=0.4;
        p.scan_glare_percent=0.7;
        p.scan_blur=0.5;
        p.scan_sharpen_amount=0.3;
        p.diffusion_filter="glimmerglass".into();
        p.print_diffusion_filter="black_pro_mist".into();
        p.diffusion_strength=0.8;
        p.print_diffusion_strength=0.8;
        let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let film=load_profile_by_name(&data,&p.film_stock).unwrap();
        let paper=load_profile_by_name(&data,&p.paper_stock).unwrap();
        let runtime=p.preview_runtime_for_film(&film);
        let pipe=Pipeline::new_with_spectral(film,paper,runtime,&data).unwrap();
        (p,pipe)
    }

    #[test]
    fn dual_zoom_reserves_peak_of_serial_fields_and_charges_both_main_crops() {
        use spektrafilm_core::pipeline::DiffusionScatteredFields;
        let (p,pipe)=dual_zoom();
        let (w,h)=(2048,1365);
        let pixels=u64::from(w)*u64::from(h);
        let halo=pipe.gpu_preview_halo_pixels(pipe.params.camera.pixel_size_um_override.unwrap());
        let plan=Stages::new(&pipe,w,h,halo,&p,128<<20,16*pixels).unwrap();
        let (cam,print)=pipe.gpu_diffusion_plans(w,h);
        let (a,b)=(cam.unwrap(),print.unwrap());
        let a=u64::from(a.small_w)*u64::from(a.small_h);
        let b=u64::from(b.small_w)*u64::from(b.small_h);
        let fixed=std::mem::size_of::<DiffusionScatteredFields>() as u64
            + pipe.gpu_halation_working_bytes(w,h).unwrap();
        assert_eq!(plan.prepass_fields, fixed+(192*a).max(36*a+192*b));
        assert_eq!(plan.prepass_frame_reserve_bytes,Some(36*pixels));
        assert_eq!(plan.main_fields, fixed+36*(a+b));
        let tile=plan.prepass.tile;
        let extent=u64::from(tile.expanded_width)*u64::from(tile.expanded_rows);
        assert_eq!(tile.estimated_bytes,MEMORY_FIXED_ESTIMATE_BYTES
            + (16+36)*pixels+plan.prepass_fields+BAND_BYTES_PER_PIXEL*extent);
        assert!(tile.estimated_bytes<=512<<20 && plan.main_base<=512<<20);
        assert!(extent<=crate::gpu_export::ZOOM_DISPATCH_PIXELS);
        assert!(plan.prepass.count<=20, "regressed to tiny dual-filter prepasses");
        let prior=tile_plan(w,h,halo,512,128<<20,76*pixels+fixed+192*(a+b)).unwrap();
        let old=Layout::choose(prior,w,h,halo,false);
        assert!(old.count>=10*plan.prepass.count);
        assert!(old.expanded_pixels>=3*plan.prepass.expanded_pixels);
        // Favorable crops at this fixed global pitch can have room for
        // more than one megapixel. Limit dispatches and charge actual size.
        for (w,h) in [(1280,960),(1190,1190),(1536,1024)] {
            let full=u64::from(w)*u64::from(h);
            let plan=Stages::new(&pipe,w,h,halo,&p,128<<20,16*full).unwrap();
            let t=plan.prepass.tile;
            let extent=u64::from(t.expanded_width)*u64::from(t.expanded_rows);
            assert!(extent<=crate::gpu_export::ZOOM_DISPATCH_PIXELS);
            assert_eq!(t.estimated_bytes,MEMORY_FIXED_ESTIMATE_BYTES
                +(16+36)*full+plan.prepass_fields+BAND_BYTES_PER_PIXEL*extent);
        }
    }

    #[test]
    #[ignore="requires serialized real Vulkan execution window"]
    fn real_gpu_dual_zoom_keeps_camera_and_print_fields_bit_exact_across_grids() {
        use spektrafilm_core::pipeline::DiffusionScatteredFields;
        let gpu=spektrafilm_gpu::wgpu_backend::WgpuBackend::new().expect("Vulkan required");
        let (p,pipe)=dual_zoom();
        let (w,h)=(2048,1365);
        let full=u64::from(w)*u64::from(h);
        let halo=pipe.gpu_preview_halo_pixels(pipe.params.camera.pixel_size_um_override.unwrap());
        let plan=Stages::new(&pipe,w,h,halo,&p,128<<20,16*full).unwrap();
        let old=tile_plan(w,h,halo,512,128<<20,76*full+pipe.gpu_diffusion_working_bytes(w,h).unwrap()
            +std::mem::size_of::<DiffusionScatteredFields>() as u64).unwrap();
        let run=|tile:TilePlan| {
            let limit=u64::from(tile.expanded_width)*u64::from(tile.expanded_rows);
            let before=gpu.thread_submits();
            let fields=pipe.diffusion_scattered_fields_gpu_preview_bounded([w,h],[tile.width,tile.rows],limit,
                |x,y,cw,ch| {
                    assert!(u64::from(cw)*u64::from(ch)<=limit);
                    Some((y..y+ch).flat_map(|r| (x*3..(x+cw)*3).map(move |k| {
                        let i=r*w*3+k;
                        if i%113==0 {2.0} else {0.02+((i*13+r*7)%251) as f32/300.}
                    })).collect())
                },||true,&gpu).unwrap();
            let submits=gpu.thread_submits()-before;
            eprintln!("dual zoom prepass {}x{} completed in {submits} submits",tile.width,tile.rows);
            (fields,submits)
        };
        let (reference,prior)=run(old);
        let (actual,next)=run(plan.prepass.tile);
        assert!(next*5<prior && gpu.is_healthy());
        assert_eq!(actual.highlight_max_raw,reference.highlight_max_raw);
        for (stage,old,new) in [("camera",reference.camera,actual.camera),
            ("print",reference.enlarger,actual.enlarger)] {
            let (old,new)=(old.unwrap(),new.unwrap());
            assert_eq!((old.small_w,old.small_h,old.d),(new.small_w,new.small_h,new.d));
            assert_eq!(old.field.len(),new.field.len());
            for (i,(a,b)) in old.field.iter().zip(&new.field).enumerate() {
                assert_eq!(a.to_bits(),b.to_bits(),"{stage} sample {i}: {a} vs {b}");
            }
        }
    }

    #[test]
    fn maximum_zoom_prepays_two_scanner_planes_for_each_actual_tile() {
        use crate::gpu_export::{zoom_tile_plan, ZOOM_DISPATCH_PIXELS};
        for (w,h) in [(2304u32,3072u32),(3072,2048),(3072,3072)] {
            let full=u64::from(w)*u64::from(h);
            let reserve=full*76+(24<<20);
            for mib in [768u32,1024] {
                let budget=u64::from(mib)<<20;
                let scanner=zoom_scanner_pixels(full,reserve,budget).unwrap();
                let main=reserve-24*(full-scanner);
                let raw=zoom_tile_plan(w,h,184,mib,128<<20,main).unwrap();
                let original=Layout::choose(raw,w,h,184,true);
                let best=zoom_alternative(original,w,h,184,mib,128<<20,main).unwrap_or(original);
                let expanded=u64::from(best.tile.expanded_width)*u64::from(best.tile.expanded_rows);
                assert!(expanded<=scanner && scanner<=ZOOM_DISPATCH_PIXELS);
                let actual=best.tile.estimated_bytes-24*(scanner-expanded);
                assert_eq!(actual,MEMORY_FIXED_ESTIMATE_BYTES+reserve-24*full+296*expanded);
                assert!(actual<=budget);
                if w==2304 && mib==768 {
                    let cold=zoom_tile_plan(w,h,184,mib,128<<20,reserve).unwrap();
                    assert!(best.count<Layout::choose(cold,w,h,184,true).count);
                }
            }
        }
        for extra in 0..296 {
            let n=536_871;
            let bytes=n*296+extra;
            let scanner=zoom_scanner_pixels(1<<20,24<<20,MEMORY_FIXED_ESTIMATE_BYTES+bytes).unwrap();
            assert!((bytes-24*scanner)/272<=scanner);
        }
    }
    #[test]
    fn compact_portra_zoom_keeps_real_linear_buffers_and_staged_limits() {
        use spektrafilm_core::{pipeline::Pipeline,profile::load_profile_by_name};
        let mut p=crate::mobile::MobileParams::default();
        p.zoom_refinement_edge=Some(3072);
        p.zoom_staged_budget_abi=Some(1);
        p.memory_budget_mi_b=624;
        p.validate().unwrap();
        let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let film=load_profile_by_name(&data,&p.film_stock).unwrap();
        let paper=load_profile_by_name(&data,&p.paper_stock).unwrap();
        let mut runtime=p.preview_runtime_for_film(&film);
        let pitch=runtime.camera.film_format_mm*1000./3072.;
        runtime.camera.pixel_size_um_override=Some(pitch);
        let pipe=Pipeline::new(film,paper,runtime);
        let halo=pipe.gpu_preview_halo_pixels(pitch);
        let pixels=2304u64*3072;
        for (w,h) in [(2304,3072),(3072,2304)] {
            let stages=Stages::new(&pipe,w,h,halo,&p,128<<20,16*pixels).unwrap();
            let peak=stages.peak(&super::super::cache::Ticket::default());
            eprintln!("Portra {w}x{h} halo={halo} peak={peak} pre={} main={}",stages.prepass.count,stages.main.count);
            assert!(peak<=624<<20);
            for stage in [stages.prepass,stages.main] {
                assert!(stage.count<=64 && stage.expanded_pixels<=5*pixels);
                assert!(u64::from(stage.tile.expanded_width)*u64::from(stage.tile.expanded_rows)<=crate::gpu_export::ZOOM_DISPATCH_PIXELS);
            }
            // External padding is rejected in preflight, before the tile optimizer.
            assert_eq!(super::super::preflight(w as i32,h as i32,&p,16*pixels+(16<<20)).unwrap_err().code,
                "MEMORY_BUDGET_TOO_SMALL");
        }
    }

    #[test]
    fn staged_zoom_charges_real_frame_lifetimes_without_lifting_the_dispatch_limit() {
        use spektrafilm_core::{pipeline::Pipeline, profile::load_profile_by_name};
        let (w,h)=(2304,3072);
        let pixels=u64::from(w)*u64::from(h);
        let mut p=crate::mobile::MobileParams::default();
        p.zoom_refinement_edge=Some(3072);
        p.memory_budget_mi_b=768;
        p.diffusion_filter="black_pro_mist".into();
        p.diffusion_strength=1.54;
        let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let film=load_profile_by_name(&data,&p.film_stock).unwrap();
        let paper=load_profile_by_name(&data,&p.paper_stock).unwrap();
        let mut runtime=p.preview_runtime_for_film(&film);
        let pitch=runtime.camera.film_format_mm*1000./3072.;
        runtime.camera.pixel_size_um_override=Some(pitch);
        let pipe=Pipeline::new(film,paper,runtime);
        let halo=pipe.gpu_preview_halo_pixels(pitch);
        let plan=|p:&crate::mobile::MobileParams,external:u64|
            Stages::new(&pipe,w,h,halo,p,128<<20,external);
        let old=plan(&p,16*pixels).unwrap();
        assert_eq!(old.prepass_frame_reserve_bytes,None);
        p.zoom_staged_budget_abi=Some(1);
        for mib in (624..=768).step_by(16).chain([1024]) {
            p.memory_budget_mi_b=mib;
            let phases=match plan(&p,16*pixels) {
                Ok(phases)=>phases,
                Err(e) if mib<736 && e.code=="MEMORY_BUDGET_TOO_SMALL"=>{
                    eprintln!("zoom {mib} safely declined at probe");continue;
                }
                Err(e)=>panic!("zoom {mib} should fit: {e:?}"),
            };
            let pre=phases.prepass.tile;
            let main=phases.main.tile;
            let active=|t:TilePlan|u64::from(t.expanded_width)*u64::from(t.expanded_rows);
            assert!(active(pre).max(active(main))<=crate::gpu_export::ZOOM_DISPATCH_PIXELS);
            let base=MEMORY_FIXED_ESTIMATE_BYTES+pixels*(16+36);
            assert_eq!(phases.prepass_frame_reserve_bytes,Some(36*pixels));
            assert_eq!(pre.estimated_bytes,base+phases.prepass_fields+active(pre)*BAND_BYTES_PER_PIXEL);
            assert_eq!(phases.main_base,base+phases.main_fields+active(main)*(BAND_BYTES_PER_PIXEL+24));
            assert_eq!(phases.finish_base,base+pixels*24);
            let peak=phases.peak(&super::super::cache::Ticket::default());
            assert_eq!(peak,pre.estimated_bytes.max(phases.main_base).max(phases.finish_base));
            assert!(peak<=u64::from(mib)<<20);
            eprintln!("zoom {mib} pre={} main={} pre_pixels={} main_pixels={} peak={peak}",
                phases.prepass.count,phases.main.count,phases.prepass.expanded_pixels,phases.main.expanded_pixels);
            if mib<768 {
                for stage in [phases.prepass,phases.main] {
                    assert!(stage.count<=64 && stage.expanded_pixels<=5*pixels);
                }
            }
            if mib==768 {
                assert!(phases.prepass.count<=old.prepass.count);
                assert_eq!(phases.main.count,old.main.count);
                assert_eq!(phases.main.expanded_pixels,old.main.expanded_pixels);
            }
            assert!(plan(&p,u64::MAX).is_err());
            assert!(plan(&p,u64::from(mib)<<20).is_err());
        }
        p.memory_budget_mi_b=736;
        assert!(matches!(Stages::new(&pipe,w,h,360,&p,128<<20,16*pixels),
            Err(e) if e.code=="MEMORY_BUDGET_TOO_SMALL"));
    }

    #[test]
    fn maximum_zoom_uses_largest_upload_crop_without_discarding_host_field() {
        use spektrafilm_core::{
            pipeline::{Pipeline,DiffusionScattered,DiffusionScatteredFields}, profile::load_profile_by_name
        };
        let mut params=super::super::MobileParams::default();
        params.zoom_refinement_edge=Some(3072);
        params.diffusion_filter="black_pro_mist".into();
        let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let film=load_profile_by_name(&data,&params.film_stock).unwrap();
        let paper=load_profile_by_name(&data,&params.paper_stock).unwrap();
        let mut runtime=params.preview_runtime_for_film(&film);
        let pitch=runtime.camera.film_format_mm*1000./3072.;
        runtime.camera.pixel_size_um_override=Some(pitch);
        let pipe=Pipeline::new(film,paper,runtime);
        let halo=pipe.gpu_preview_halo_pixels(pitch);
        for (w,h,budget) in [(2304,3072,768),(3072,2048,1024),(3072,3072,1024)] {
            params.memory_budget_mi_b=budget;
            let pixels=u64::from(w)*u64::from(h);
            let phases=Stages::new(&pipe,w,h,halo,&params,128<<20,16*pixels).unwrap();
            let main=phases.main.tile;
            let upload=phases.camera_upload.expect("3072 must use actual footprints");
            let [sw,sh,d]=upload.grid;
            assert!(upload.saved>0);
            let metadata=std::mem::size_of::<DiffusionScatteredFields>() as u64;
            let psf=pipe.gpu_halation_working_bytes(w,h).unwrap();
            assert_eq!(phases.main_fields,metadata+psf+36*u64::from(sw)*u64::from(sh)-upload.saved);
            let actual=MEMORY_FIXED_ESTIMATE_BYTES+pixels*(16+36)+phases.main_fields+
                u64::from(main.expanded_width)*u64::from(main.expanded_rows)*(BAND_BYTES_PER_PIXEL+24);
            assert_eq!(actual,phases.main_base);
            assert!(actual<=u64::from(budget)<<20);
            let mut fields=DiffusionScatteredFields{
                camera:Some(DiffusionScattered{small_w:sw,small_h:sh,d,field:vec![0.;(sw*sh*3) as usize],
                    crop:None,disk:None,p_s:0.1}),..Default::default()};
            assert!(phases.fields_fit(&fields,psf));
            assert!(!phases.fields_fit(&fields,psf+1));
            fields.camera.as_mut().unwrap().crop=Some([0,0,sw,sh]);
            assert!(!phases.fields_fit(&fields,psf));
            fields.camera.as_mut().unwrap().crop=None;
            fields.camera.as_mut().unwrap().field.reserve_exact(1);
            assert!(!phases.fields_fit(&fields,psf));
        }
    }

    #[test]
    fn landscape_zoom_charges_both_crop_buffers_and_the_whole_host_field() {
        use spektrafilm_core::pipeline::{DiffusionScattered,DiffusionScatteredFields};
        let (w,h,halo)=(2048,1536,124);
        let (sw,sh,d)=(683,512,3);
        let metadata=std::mem::size_of::<DiffusionScatteredFields>() as u64;
        let fields=36*u64::from(sw)*u64::from(sh)+metadata;
        let outside=76*u64::from(w)*u64::from(h);
        let main=Layout::choose(tile_plan(w,h,halo,512,128<<20,outside+fields).unwrap(),w,h,halo,true);
        let upload=CameraUpload::for_layout([sw,sh,d],w,h,halo,&main).unwrap();
        assert_eq!(main.count,8);
        assert_eq!(fields-upload.saved,metadata+12*683*512+24*255*298);
        assert!(CameraUpload::for_layout([sw-1,sh,d],w,h,halo,&main).is_none());
        let live=main.tile.estimated_bytes-24*(u64::from(w)*u64::from(h)-
            u64::from(main.tile.expanded_width)*u64::from(main.tile.expanded_rows))
            +main.expanded_pixels*12+super::super::cache::OVERHEAD;
        assert!(live>512<<20 && live-upload.saved<=512<<20);
        let plan=Stages{halo,pointwise:false,film_log_peak:None,prepass:main,main,prepass_fields:fields,prepass_frame_reserve_bytes:None,main_fields:fields-upload.saved,
            camera_upload:Some(upload),main_base:0,finish_base:0,original_negative:None};
        let mut rendered=DiffusionScatteredFields{
            camera:Some(DiffusionScattered{small_w:sw,small_h:sh,d,field:vec![0.;(sw*sh*3) as usize],
                crop:None,disk:None,p_s:0.5}),..Default::default()};
        assert!(plan.fields_fit(&rendered,0));
        assert!(!plan.fields_fit(&rendered,1));
        rendered.camera.as_mut().unwrap().d=2;
        assert!(!plan.fields_fit(&rendered,0));
        rendered.camera.as_mut().unwrap().d=d;
        rendered.camera.as_mut().unwrap().field.reserve_exact(1);
        assert!(!plan.fields_fit(&rendered,0));
    }

    #[test]
    fn portrait_zoom_uses_same_number_of_tiles_as_landscape_with_room_for_replay() {
        use spektrafilm_core::pipeline::DiffusionScatteredFields;
        let (w, h, halo) = (1536, 2048, 124);
        let outside = 76 * 1536 * 2048;
        let fields = 36 * 512 * 683 + std::mem::size_of::<DiffusionScatteredFields>() as u64;
        let reserved = outside + fields;
        let original = Layout::choose(tile_plan(w,h,halo,512,128<<20,reserved).unwrap(),w,h,halo,true);
        let alt = zoom_alternative(original,w,h,halo,512,128<<20,reserved).unwrap();
        assert_eq!((original.count, alt.count), (10, 8));
        assert_eq!((alt.tile.width, alt.tile.rows), (768, 512));
        let (ew, sx) = extent(w, alt.tile.width, halo);
        let (eh, sy) = extent(h, alt.tile.rows, halo);
        assert_eq!((alt.tile.expanded_width, alt.tile.expanded_rows), (ew, eh));
        assert_eq!(alt.expanded_pixels, sx*sy);
        let upload = CameraUpload::for_layout([512,683,3],w,h,halo,&alt).unwrap();
        let peak = alt.tile.estimated_bytes - 24*(1536*2048-u64::from(ew)*u64::from(eh))
            - upload.saved + alt.expanded_pixels*12 + super::super::cache::OVERHEAD;
        assert!(peak <= 512<<20 && alt.expanded_pixels < original.expanded_pixels);
        assert!(zoom_alternative(original,w,h,halo,512,1<<20,reserved).is_none());
        assert!(zoom_alternative(original,w,h,halo,256,128<<20,reserved).is_none());
    }

    #[test]
    fn clipped_edges_avoid_the_fourteen_row_tail() {
        for budget in [508, 512] {
            let outside = 1152 * 1536 * 76 + 152;
            let original = tile_plan(1152, 1536, 94, budget, 128 << 20, outside).unwrap();
            let layout = Layout::choose(original, 1152, 1536, 94, true);
            assert_eq!(layout.count, 2);
            assert_eq!((layout.tile.width, layout.tile.rows), (1152, 768));
            assert_eq!(layout.tile.expanded_rows, 862);
            assert_eq!(layout.expanded_pixels, 2 * 1152 * 862);
            assert_eq!(layout.tile.estimated_bytes, MEMORY_FIXED_ESTIMATE_BYTES + outside
                + 1152 * 862 * BAND_BYTES_PER_PIXEL);
            assert!(layout.tile.estimated_bytes + layout.expanded_pixels * 12 + 65536 <= u64::from(budget) << 20);
        }
    }
    #[test]
    fn no_increase_in_admitted_peak_or_work() {
        for (w,h) in [(1536,1152),(1025,683),(1152,1536),(1536,1536),(614,1),(64,65)] {
            for halo in [0,1,47,94,201,480] {
                for budget in [128,224,384,508,512] {
                    let outside = u64::from(w)*u64::from(h)*76;
                    let Ok(initial) = tile_plan(w,h,halo,budget,128 << 20,outside) else {continue};
                    let before = Layout::choose(initial,w,h,halo,false);
                    let after = Layout::choose(initial,w,h,halo,true);
                    assert!(after.expanded_pixels <= before.expanded_pixels && after.count <= before.count);
                    assert!(after.tile.estimated_bytes <= initial.estimated_bytes);
                    assert_eq!(after.tile.estimated_bytes, MEMORY_FIXED_ESTIMATE_BYTES + outside
                        + u64::from(after.tile.expanded_width) * u64::from(after.tile.expanded_rows) * BAND_BYTES_PER_PIXEL);
                }
            }
        }
    }
}
