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
        let tile=|fields:u64|crate::gpu_export::tile_plan(width,height,halo,params.memory_budget_mi_b,
            binding,outside.checked_add(fields).ok_or_else(budget_err)?)
            .map_err(|e|if e.code=="GPU_MEMORY_BUDGET"{budget_err()}else{e});
        let initial=tile(prepass_fields)?;
        // The prepass reduction order is part of its identity. Keep its
        // original geometry even when the main stage can use a larger tile.
        let prepass=Layout::choose(initial,width,height,halo,params.zoom_refinement_edge.is_none());
        let later=if prepass_fields==main_fields {initial} else {tile(main_fields)?};
        let main=Layout::choose(later,width,height,halo,true);
        let full=u64::from(width)*u64::from(height);
        let expanded=u64::from(main.tile.expanded_width)*u64::from(main.tile.expanded_rows);
        // Retain the original preflight, binding limit and geometry. Narrow
        // only the active main-pass charge for one in-memory camera field.
        let camera_upload=if params.zoom_refinement_edge==Some(2048) && main_fields>metadata {
            match pipe.gpu_diffusion_plans(width,height) {
                (Some(c),None)=>CameraUpload::for_layout([c.small_w,c.small_h,c.d],width,height,halo,&main),
                _=>None,
            }
        } else {None};
        let saved=camera_upload.map_or(0,|c|c.saved);
        let main_fields=main_fields.checked_sub(saved).ok_or_else(budget_err)?;
        let main_base=(main.tile.estimated_bytes-24*(full-expanded)).checked_sub(saved).ok_or_else(budget_err)?;
        let finish_base=super::MEMORY_FIXED_ESTIMATE_BYTES+outside;
        Ok(Self{halo,prepass,main,prepass_fields,main_fields,main_base,finish_base,camera_upload})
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
            camera_upload:Some(upload),main_base:0,finish_base:0};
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
