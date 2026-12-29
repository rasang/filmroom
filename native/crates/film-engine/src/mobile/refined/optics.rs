//! Reuse the camera prepass only. Front produces the unfiltered exposure
//! and global highlight maximum. The Gaussian sum depends on the field grid,
//! sigmas and coefficients. Only the subsequent per-tile mix reads p_s.
//! A changed mix still requires fresh film, grain, print and scan stages.
use super::{plan, MobileParams, Pipeline};
use sha2::{Digest, Sha256};
use spektrafilm_core::pipeline::DiffusionScatteredFields;

#[derive(Clone, Copy, Debug)]
pub(super) struct OpticsKey {
    fingerprint: [u8; 32],
    geometry: [u32; 3],
    highlight: bool,
    p_s: f32,
}

pub(super) struct Optics {
    key: OpticsKey,
    fields: DiffusionScatteredFields,
}

impl OpticsKey {
    // Geometry is bounded by the admitted preview grid. Capture accepts
    // exactly one full-size allocation with no excess capacity.
    pub(super) fn bytes(self) -> u64 {
        let [w, h, _] = self.geometry;
        std::mem::size_of::<Optics>() as u64 + u64::from(w) * u64::from(h) * 12
    }
}

impl Optics {
    #[allow(clippy::too_many_arguments)]
    pub(super) fn key(
        pipe: &Pipeline, input_digest: [u8; 32], width: u32, height: u32,
        params: &MobileParams, prepass: &plan::Layout, halo: u32, adapter: &str,
    ) -> Option<OpticsKey> {
        if params.mode != "preview" || !params.use_gpu || params.preview_source.is_none()
            || params.pre_imaging.is_some() || pipe.params.gpu_render_mode.is_reference()
            || width > super::ZOOM_MAX_EDGE || height > super::ZOOM_MAX_EDGE
        {
            return None;
        }
        let (camera, enlarger) = pipe.gpu_diffusion_plans(width, height);
        // PrintLinear is downstream of the camera mix. Its global scatter
        // must be computed afresh even for a change in camera strength.
        if enlarger.is_some() { return None; }
        let plan = camera?;
        if plan.d == 0 || plan.small_w != width.div_ceil(plan.d) || plan.small_h != height.div_ceil(plan.d)
            || !plan.p_s.is_finite() || plan.p_s <= 0.0
            || plan.sigmas.is_empty() || plan.sigmas.len() != plan.coeffs.len()
            || !spektrafilm_gpu::finite_f32(&plan.sigmas)
            || !spektrafilm_gpu::finite_f32(plan.coeffs.as_flattened())
        {
            return None;
        }

        // Preserve the full input identity, metering, resolved pitch,
        // projection settings, halation and data revision. Include prepass
        // geometry because the tile grid can change Front's reduction path.
        let mut prefix = params.clone();
        prefix.brightness_ev = 0.;
        prefix.print_exposure_ev = 0.;
        prefix.diffusion_strength = 1.;
        prefix.memory_budget_mi_b = 0;
        let mut camera = pipe.params.camera.clone();
        camera.diffusion_filter.strength = 1.;
        let halation = &pipe.params.film_render.halation;
        let geometry = [plan.small_w, plan.small_h, plan.d];
        let settings = serde_json::to_vec(&(
            "refined-camera-scatter-v1", adapter, spektrafilm_gpu::RESIDENT_APPROXIMATION_VERSION,
            pipe.params.gpu_render_mode, width, height, halo, prepass.tile.width, prepass.tile.rows,
            geometry, plan.sigmas.len(), &camera, halation, &prefix,
        )).ok()?;
        let mut fingerprint = Sha256::new();
        fingerprint.update(settings);
        fingerprint.update(input_digest);
        fingerprint.update(bytemuck::cast_slice::<f32, u8>(&plan.sigmas));
        fingerprint.update(bytemuck::cast_slice::<[f32; 3], u8>(&plan.coeffs));
        Some(OpticsKey {
            fingerprint: fingerprint.finalize().into(),
            geometry,
            highlight: halation.boost_ev != 0.0 || halation.headroom_active(),
            p_s: plan.p_s,
        })
    }

    pub(super) fn capture(key: OpticsKey, fields: DiffusionScatteredFields) -> Option<Self> {
        let camera = fields.camera.as_ref()?;
        let len = (camera.small_w as usize).checked_mul(camera.small_h as usize)?.checked_mul(3)?;
        if fields.enlarger.is_some() || camera.disk.is_some() || camera.crop.is_some()
            || [camera.small_w, camera.small_h, camera.d] != key.geometry
            || camera.p_s.to_bits() != key.p_s.to_bits()
            || camera.field.len() != len || camera.field.capacity() != len
            || fields.highlight_max_raw.is_some() != key.highlight
            || fields.highlight_max_raw.is_some_and(|v| !v.is_finite() || v < 0.)
            || !spektrafilm_gpu::finite_f32(&camera.field)
        {
            return None;
        }
        Some(Self { key, fields })
    }

    // Exclusive ownership keeps the validated field immutable between
    // capture and replay. Updating p_s requires no copy of the image.
    pub(super) fn reuse(mut self, key: OpticsKey) -> Option<DiffusionScatteredFields> {
        if self.key.fingerprint != key.fingerprint { return None; }
        self.fields.camera.as_mut()?.p_s = key.p_s;
        Some(self.fields)
    }

    /// Passive ownership only. During rendering this Vec is already in
    /// retained_working_bytes() alongside the GPU crop and upload staging.
    pub(super) fn bytes(&self) -> u64 {
        std::mem::size_of::<Self>() as u64
            + self.fields.camera.as_ref().map_or(0, |c| c.field.capacity() as u64 * 4)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mobile::PreviewSourceIdentity;
    use spektrafilm_core::{pipeline::DiffusionScattered, profile::load_profile_by_name};

    fn fixture() -> (MobileParams, Pipeline, plan::Layout) {
        let mut p = MobileParams::default();
        p.diffusion_filter = "black_pro_mist".into();
        p.highlight_boost_ev = 0.5;
        p.preview_source = Some(PreviewSourceIdentity {
            source_revision: "photo".into(), mapping_revision: "grid".into(), data_revision: "data".into(),
        });
        let data = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let film = load_profile_by_name(&data, &p.film_stock).unwrap();
        let paper = load_profile_by_name(&data, &p.paper_stock).unwrap();
        let runtime = p.preview_runtime_for_film(&film);
        let pipe = Pipeline::new(film, paper, runtime);
        let base = crate::gpu_export::tile_plan(1151, 1535, 94, 512, 128 << 20, 0).unwrap();
        (p, pipe, plan::Layout::choose(base, 1151, 1535, 94, true))
    }

    fn fields(key: OpticsKey) -> DiffusionScatteredFields {
        let [small_w, small_h, d] = key.geometry;
        DiffusionScatteredFields {
            camera: Some(DiffusionScattered {
                disk: None, crop: None, small_w, small_h, d, p_s: key.p_s,
                field: vec![0.5; (small_w * small_h * 3) as usize],
            }),
            enlarger: None, highlight_max_raw: key.highlight.then_some(4.25),
        }
    }

    #[test]
    fn camera_strength_reuses_the_field_and_maximum_but_updates_the_mix() {
        let (mut p, mut pipe, layout) = fixture();
        let key = |pipe: &Pipeline, p: &MobileParams|
            Optics::key(pipe, [1; 32], 1151, 1535, p, &layout, 94, "gpu").unwrap();
        let first = key(&pipe, &p);
        assert!(first.highlight);
        let field = fields(first);
        let allocation = field.camera.as_ref().unwrap().field.as_ptr();
        let stored = Optics::capture(first, field).unwrap();
        assert_eq!(stored.bytes(), first.bytes());
        p.diffusion_strength = 0.83;
        p.brightness_ev = 0.25;
        p.print_exposure_ev = -0.5;
        pipe.params = p.preview_runtime_for_film(&pipe.film);
        let next = key(&pipe, &p);
        assert_ne!(next.p_s, first.p_s);
        let warm = stored.reuse(next).unwrap();
        assert_eq!(warm.highlight_max_raw, Some(4.25));
        let camera = warm.camera.unwrap();
        assert_eq!(camera.p_s.to_bits(), next.p_s.to_bits());
        assert_eq!(camera.field.as_ptr(), allocation);
    }

    #[test]
    fn projection_input_grid_or_highlight_changes_require_a_fresh_field() {
        let (p, mut pipe, layout) = fixture();
        let key = |pipe: &Pipeline, p: &MobileParams, layout: &plan::Layout, digest, adapter: &str|
            Optics::key(pipe, digest, 1151, 1535, p, layout, 94, adapter);
        let first = key(&pipe, &p, &layout, [1; 32], "gpu").unwrap();
        let miss = |other: OpticsKey| assert_ne!(first.fingerprint, other.fingerprint);
        miss(key(&pipe, &p, &layout, [2; 32], "gpu").unwrap());
        miss(key(&pipe, &p, &layout, [1; 32], "other").unwrap());
        let mut changed = layout;
        changed.tile.rows -= 1;
        miss(key(&pipe, &p, &changed, [1; 32], "gpu").unwrap());
        let edits: &[fn(&mut MobileParams)] = &[
            |p| p.preview_source.as_mut().unwrap().data_revision.push('2'),
            |p| p.preview_source.as_mut().unwrap().mapping_revision.push('2'),
            |p| p.preview_source.as_mut().unwrap().source_revision.push('2'),
            |p| p.film_exposure_ev = 0.25, |p| p.highlight_boost_ev = 0.75,
            |p| p.diffusion_size = 1.5, |p| p.diffusion_filter = "glimmerglass".into(),
        ];
        for edit in edits {
            let mut q = p.clone();
            edit(&mut q);
            miss(key(&pipe, &q, &layout, [1; 32], "gpu").unwrap());
        }
        pipe.params.camera.preview_metered_ev = Some(-0.25);
        miss(key(&pipe, &p, &layout, [1; 32], "gpu").unwrap());
        pipe.params.camera.preview_metered_ev = None;
        pipe.params.camera.diffusion_filter.halo_intensity = 0.75;
        let next = key(&pipe, &p, &layout, [1; 32], "gpu").unwrap();
        assert!(Optics::capture(first, fields(first)).unwrap().reuse(next).is_none());
        pipe.params.enlarger.diffusion_filter.active = true;
        pipe.params.enlarger.diffusion_filter.filter_family = "black_pro_mist".into();
        assert!(key(&pipe, &p, &layout, [1; 32], "gpu").is_none());
    }

    #[test]
    fn rejects_partial_nonfinite_or_unaccounted_fields() {
        let (p, pipe, layout) = fixture();
        let key = Optics::key(&pipe, [1; 32], 31, 23, &p, &layout, 94, "gpu").unwrap();
        let edits: &[fn(&mut DiffusionScatteredFields)] = &[
            |f| f.highlight_max_raw = None, |f| f.highlight_max_raw = Some(f32::NAN),
            |f| f.enlarger = f.camera.clone(),
            |f| f.camera.as_mut().unwrap().crop = Some([0, 0, 1, 1]),
            |f| f.camera.as_mut().unwrap().p_s = 0.0,
            |f| f.camera.as_mut().unwrap().d += 1,
            |f| f.camera.as_mut().unwrap().field[0] = f32::INFINITY,
            |f| f.camera.as_mut().unwrap().field.reserve(1),
            |f| f.camera.as_mut().unwrap().field.truncate(3),
        ];
        for edit in edits {
            let mut bad = fields(key);
            edit(&mut bad);
            assert!(Optics::capture(key, bad).is_none());
        }
    }
}
