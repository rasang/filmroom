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
    pub prepass: Layout,
    pub main: Layout,
    pub prepass_fields: u64,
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
        use spektrafilm_core::pipeline::DiffusionScatteredFields;
        let budget_err=||super::error("MEMORY_BUDGET_TOO_SMALL");
        let outside=super::outside_bytes(width,height,external)?;
        let metadata=std::mem::size_of::<DiffusionScatteredFields>() as u64;
        let prepass_fields=pipe.gpu_diffusion_working_bytes(width,height)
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
        let initial=tile(outside.checked_add(prepass_fields).ok_or_else(budget_err)?)?;
        // This is the charged prepass grid, independent of the main pass.
        // Pointwise camera work can regroup complete boxes under its limit.
        // Each box and every spatial pass preserve their reduction order.
        let prepass=Layout::choose(initial,width,height,halo,params.zoom_refinement_edge.is_none());
        let full=u64::from(width)*u64::from(height);
        let budget=u64::from(params.memory_budget_mi_b)<<20;
        let reserved=outside.checked_add(main_fields).ok_or_else(budget_err)?;
        let scanner_pixels=if hd {zoom_scanner_pixels(full,reserved,budget).ok_or_else(budget_err)?}
            else {full};
        let reserved=reserved.checked_sub(24*(full-scanner_pixels)).ok_or_else(budget_err)?;
        let later=if !hd && prepass_fields==main_fields {initial} else {tile(reserved)?};
        let original=Layout::choose(later,width,height,halo,true);
        let zoom=params.zoom_refinement_edge==Some(2048);
        let camera_grid=if zoom && main_fields>metadata {
            match pipe.gpu_diffusion_plans(width,height) {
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
        Ok(Self{halo,prepass,main,prepass_fields,main_fields,main_base,finish_base,camera_upload,original_negative})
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
            .max(self.main_base+ticket.negative_bytes+overhead)
            .max(self.finish_base+ticket.reserve)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{gpu_export::tile_plan, mobile::MEMORY_FIXED_ESTIMATE_BYTES};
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
        let plan=Stages{halo,prepass:main,main,prepass_fields:fields,main_fields:fields-upload.saved,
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
