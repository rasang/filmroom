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
        let main_base=main.tile.estimated_bytes-24*(full-expanded);
        let finish_base=super::MEMORY_FIXED_ESTIMATE_BYTES+outside;
        Ok(Self{halo,prepass,main,prepass_fields,main_fields,main_base,finish_base})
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
