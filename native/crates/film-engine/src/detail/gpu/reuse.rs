//! A bounded hand-off between consecutive original-grid workers for a single
//! app-owned photo. Never share a Pipeline, GPU buffer or mutable pixel array.
use super::{
    CachedTile, DetailConfig, DetailError, DiffusionScatteredFields, File, MAX_CACHE_ENTRIES, MIB,
    ORIGINAL_ALGORITHM, Pipeline, Rect,
};
use sha2::{Digest, Sha256};
use spektrafilm_core::prepared_spectral::PreparedSpectralCache;
use spektrafilm_math::image::ImageBuf;
use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};

type Digest32 = [u8; 32];
type Tiles = BTreeMap<Rect, CachedTile>;

// The revision names the private immutable snapshot, not a user path. The
// open descriptor catches replacement or in-place edits even if a caller
// supplies identical revision strings or restores a coarse timestamp.
#[derive(Clone, Copy, PartialEq, Eq, Debug, serde::Serialize)]
pub(super) struct Stamp([i128; 7]);
impl Stamp {
    #[cfg(unix)]
    pub(super) fn read(file: &File) -> Option<Self> {
        use std::os::unix::fs::MetadataExt;
        let m = file.metadata().ok()?;
        m.is_file().then(|| {
            Self([
                m.dev().into(),
                m.ino().into(),
                m.len().into(),
                m.mtime().into(),
                m.mtime_nsec().into(),
                m.ctime().into(),
                m.ctime_nsec().into(),
            ])
        })
    }
    #[cfg(not(unix))]
    pub(super) fn read(_: &File) -> Option<Self> {
        None
    }
    pub(super) fn check(self, file: &File) -> Result<(), DetailError> {
        let current = Self::read(file);
        if current == Some(self) {
            return Ok(());
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            // Removing the last name changes ctime but the immutable handle
            // is still readable by its current worker. Never park it again.
            if current.is_some_and(|now| now.0[..5] == self.0[..5]) && file.metadata()?.nlink() == 0 {
                return Ok(());
            }
        }
        Err(DetailError::InvalidGeometry("Original input changed".into()))
    }
}

#[derive(Debug, Clone, Copy)]
struct CameraKey {
    scatter: Digest32,
    front: Digest32,
    grid: [u32; 3],
    mix: f32,
    highlight: bool,
}
impl CameraKey {
    fn bytes(self) -> usize {
        self.grid[0] as usize * self.grid[1] as usize * 12
    }
    // The checked field wrapper validates every float once after construction.
    fn matches(self, fields: &DiffusionScatteredFields) -> bool {
        let Some(cam) = fields.camera.as_ref() else {
            return false;
        };
        fields.enlarger.is_none()
            && cam.disk.is_none()
            && cam.crop.is_none()
            && [cam.small_w, cam.small_h, cam.d] == self.grid
            && self.mix.to_bits() == cam.p_s.to_bits()
            && cam.field.len() * 4 == self.bytes()
            && cam.field.capacity() == cam.field.len()
            && fields.highlight_max_raw.is_some() == self.highlight
            && fields.highlight_max_raw.is_none_or(|v| v.is_finite() && v >= 0.)
    }
}

#[derive(Debug, Clone, Copy)]
pub(super) struct Keys {
    linear: Digest32,
    camera: Option<CameraKey>,
    maximum: Option<Digest32>,
}
impl Keys {
    pub(super) fn new(
        c: &DetailConfig,
        pipe: &Pipeline,
        source: Stamp,
        assets: Digest32,
        // Canonical prepass, binding limit, actual grid and optical support.
        prepass: [u32; 2],
        pixels: u64,
        shape: [usize; 3],
        adapter: &str,
        binding: u64,
    ) -> Option<Self> {
        if !c.original_grid
            || !c.original_patch_only
            || c.params.mode != "preview"
            || !c.params.use_gpu
            || c.params.pre_imaging.is_some()
            || pipe.params.gpu_render_mode.is_reference()
        {
            return None;
        }
        let stamp = serde_json::to_vec(&(
            ("original-pass-v4", crate::preview_experiment::unified(), crate::preview_experiment::v18(), crate::preview_experiment::geometry(),
                crate::preview_experiment::transport(), crate::preview_experiment::fields()),
            ORIGINAL_ALGORITHM,
            spektrafilm_gpu::RESIDENT_APPROXIMATION_VERSION,
            cfg!(feature = "precision-f64"),
            adapter,
            binding,
            (source, assets),
            (&c.source_revision, &c.mapping_revision, &c.data_revision),
            [c.width, c.height],
            prepass,
            pixels,
            pipe.params.gpu_render_mode,
            pipe.params.camera.pixel_size_um_override?,
            &pipe.params.film_render.halation,
        ))
        .ok()?;
        let digest = |a: &[u8], b: &[u8]| -> Digest32 {
            let mut h = Sha256::new();
            h.update(&stamp);
            h.update((a.len() as u64).to_le_bytes());
            h.update(a);
            h.update(b);
            h.finalize().into()
        };
        // Before the final double-precision display transform, only brightness
        // may differ. Keep the original extent, seed, optical model and color.
        let mut p = c.params.clone();
        p.brightness_ev = 0.;
        // The full-frame budget can switch the selected gamut and physical
        // endpoints even if the visible proof rectangle remains identical.
        let linear = digest(&serde_json::to_vec(&(&p, &pipe.params.camera, shape,
            c.memory_budget_bytes)).ok()?, b"linear-v2");
        // The full-resolution maximum precedes camera diffusion. Include
        // the actual source/assets, pitch, calibration, AE, device, mode and
        // highlight controls even when no camera filter is installed.
        let mut optics = pipe.params.camera.clone();
        let h = &pipe.params.film_render.halation;
        let highlight = h.boost_ev != 0. || h.headroom_active();
        let mut filter = std::mem::take(&mut optics.diffusion_filter);
        filter.strength = 1.;
        p.print_exposure_ev = 0.;
        p.diffusion_filter.clear();
        p.diffusion_strength = 1.;
        p.diffusion_size = 1.;
        let (plan, print) = pipe.gpu_diffusion_plans(c.width, c.height);
        let maximum = if crate::preview_experiment::fields() && highlight && print.is_none() {
            Some(digest(&serde_json::to_vec(&(&p, &optics)).ok()?, b"maximum"))
        } else { None };
        let camera = (|| {
            if print.is_some() {
                return None;
            }
            let plan = plan?;
            if plan.d == 0
                || plan.small_w != c.width.div_ceil(plan.d)
                || plan.small_h != c.height.div_ceil(plan.d)
                || plan.sigmas.is_empty()
                || plan.sigmas.len() != plan.coeffs.len()
                || !plan.p_s.is_finite()
                || plan.p_s <= 0.
                || !spektrafilm_gpu::finite_f32(&plan.sigmas)
                || !spektrafilm_gpu::finite_f32(plan.coeffs.as_flattened())
            {
                return None;
            }
            let grid = [plan.small_w, plan.small_h, plan.d];
            // At a different full-frame budget the same camera grid may
            // follow the resident shader's f32 reduction and accumulation.
            let front = digest(&serde_json::to_vec(&(p, optics, grid, highlight,
                (c.memory_budget_bytes / super::MIB).min(512))).ok()?, b"front-v2");
            // A new positive mix weight is legal only when the unblended
            // kernel (including actual device coefficients) is identical.
            let mut h = Sha256::new();
            h.update(front);
            h.update(serde_json::to_vec(&(filter, plan.sigmas.len())).ok()?);
            h.update(bytemuck::cast_slice::<f32, u8>(&plan.sigmas));
            h.update(bytemuck::cast_slice::<[f32; 3], u8>(&plan.coeffs));
            Some(CameraKey {
                scatter: h.finalize().into(),
                front,
                grid,
                mix: plan.p_s,
                highlight,
            })
        })();
        Some(Self { linear, camera, maximum })
    }
}

struct Parked {
    keys: Keys,
    fields: Option<DiffusionScatteredFields>,
    tiles: Tiles,
}
#[derive(Default)]
struct State {
    retired: bool,
    serial: u64,
    parked: Option<Parked>,
    // Only usable with the matching successfully parked camera field.
    small: Option<ImageBuf>,
    // Keep exactly one optical field across a filter-off interlude.
    // It is moved from an already charged slot, never duplicated.
    spare: Option<(Digest32, CameraKey, DiffusionScatteredFields)>,
    maxima: [Option<(Digest32, f32)>; 4],
    // Only complete checked camera fields, never partial rectangles or
    // recipe-dependent final tiles. Newest first. These owners share
    // the existing passive budget with "parked", "small" and "spare".
    history: Vec<(CameraKey, DiffusionScatteredFields)>,
}

impl State {
    fn remember(&mut self, key:CameraKey, fields:DiffusionScatteredFields) {
        if !crate::preview_experiment::unified() || !key.matches(&fields) {return;}
        self.history.retain(|(k,_)|k.scatter!=key.scatter);
        self.history.insert(0,(key,fields));
        self.history.truncate(3);
    }

    fn trim_history(&mut self, limit:usize) -> usize {
        let mut kept=0;
        self.history.retain(|(key,_)| {
            if key.bytes()>limit-kept { return false; }
            kept+=key.bytes();
            true
        });
        kept
    }
}
pub(crate) struct ReuseSlot {
    data: PathBuf,
    bytes: usize,
    passive: usize,
    pub(crate) spectral: Option<PreparedSpectralCache>,
    state: Mutex<State>,
}
impl ReuseSlot {
    pub(crate) fn new(data: &Path, bytes: usize) -> Option<Self> {
        if ![8 * MIB, 24 * MIB, 48 * MIB].contains(&bytes) {
            return None;
        }
        let spectral = (bytes >= 24 * MIB).then(PreparedSpectralCache::default);
        // Include space for the index, container metadata and key. Spectral
        // cache separately charges every live Arc, calibration and Vec capacity.
        let passive = bytes - 128 * 1024 - if spectral.is_some() { 8 * MIB } else { 0 };
        Some(Self {
            data: data.into(),
            bytes,
            passive,
            spectral,
            state: Mutex::default(),
        })
    }
    pub(crate) fn matches(&self, data: &Path, bytes: usize) -> bool {
        self.bytes == bytes && self.data == data
    }
    pub(crate) fn active(&self) -> bool {
        self.state.lock().is_ok_and(|s| !s.retired)
    }
    /// The installer commits its immutable data manifest last. Require its
    /// native digest to match the revision used for metering and identity.
    /// Also guard replaced profiles/LUTs under a stale manifest.
    pub(super) fn assets(&self, c: &DetailConfig) -> Option<Digest32> {
        use std::io::Read;
        let mut manifest = Vec::new();
        let input = File::open(self.data.join(".prepared-v2")).ok()?;
        input.take(1024 * 1024 + 1).read_to_end(&mut manifest).ok()?;
        if manifest.len() > 1024 * 1024 || format!("{:x}", Sha256::digest(&manifest)) != c.data_revision {
            return None;
        }
        let mut hash = Sha256::new();
        let mut stamp = |name: &str| -> Option<()> {
            let file = File::open(self.data.join(name)).ok()?;
            hash.update(serde_json::to_vec(&Stamp::read(&file)?).ok()?);
            Some(())
        };
        for stock in [&c.params.film_stock, &c.params.paper_stock] {
            if stock != "none" {
                stamp(&format!("profiles/{stock}.json"))?;
            }
        }
        stamp("luts/spectral_upsampling/irradiance_xy_tc.npy")?;
        stamp("filters/neutral_print_filters.json")?;
        Some(hash.finalize().into())
    }
    pub(crate) fn retire(&self) -> Result<(), DetailError> {
        let mut state = self
            .state
            .lock()
            .map_err(|_| DetailError::Processing("Original reuse lock".into()))?;
        state.retired = true;
        state.parked = None;
        state.small = None;
        state.spare = None;
        state.history.clear();
        state.maxima = [None; 4];
        if let Some(cache) = &self.spectral {
            cache.set_enabled(false);
            let stats = cache.stats();
            if !stats.available
                || stats.enabled
                || stats.retained_entries != 0
                || stats.calibration_retained_bytes != 0
            {
                return Err(DetailError::Processing("Spectral retirement unavailable".into()));
            }
        }
        Ok(())
    }
    pub(super) fn take(self: &Arc<Self>, keys: Keys, stage: usize) -> Option<(Lease, Incoming)> {
        let mut s = self.state.lock().ok()?;
        if s.retired {
            return None;
        }
        s.serial = s.serial.checked_add(1)?;
        let mut incoming = Incoming::default();
        let mut small = s.small.take();
        incoming.maximum = keys.maximum.and_then(|key| {
            s.maxima.iter().flatten().find(|(k, _)| *k == key).map(|(_, value)| *value)
        });
        if let Some((key, old, mut fields)) = s.spare.take()
            && old.matches(&fields)
        {
            if let Some(new) = keys.camera && new.scatter == old.scatter {
                fields.camera.as_mut()?.p_s = new.mix;
                incoming.fields = Some(fields);
            } else if keys.camera.is_none() && Some(key)==keys.maximum {
                // Further edits while the filter remains off.
                s.spare = Some((key, old, fields));
            } else {
                s.remember(old,fields);
            }
        }
        if let Some(parked) = s.parked.take() {
            if parked.keys.linear == keys.linear {
                incoming.tiles = parked.tiles;
                prune(&mut incoming.tiles, stage);
            }
            if let (Some(old), Some(mut fields)) = (parked.keys.camera, parked.fields)
                && old.matches(&fields)
            {
                if let Some(new) = keys.camera {
                    if old.scatter == new.scatter {
                        fields.camera.as_mut()?.p_s = new.mix;
                        incoming.fields = Some(fields);
                        s.small = small.take();
                    } else {
                        if old.front == new.front && (!new.highlight ||
                            (incoming.maximum.is_some() && incoming.maximum == fields.highlight_max_raw)) {
                            incoming.front = small.take();
                        }
                        s.remember(old,fields);
                    }
                } else if let Some(key) = keys.maximum
                    && parked.keys.maximum == Some(key) && old.highlight
                {
                    s.spare = Some((key, old, fields));
                } else {
                    s.remember(old,fields);
                }
            }
        }
        if incoming.fields.is_none() && crate::preview_experiment::unified()
            && let Some(new)=keys.camera
            && let Some(i)=s.history.iter().position(|(old,fields)| {
                old.scatter==new.scatter && old.matches(fields)
            })
        {
            let (_,mut fields)=s.history.remove(i);
            fields.camera.as_mut()?.p_s=new.mix;
            incoming.front=None;
            incoming.fields=Some(fields);
        }
        Some((
            Lease {
                slot: self.clone(),
                serial: s.serial,
                keys,
            },
            incoming,
        ))
    }
}

#[derive(Default)]
pub(super) struct Incoming {
    pub(super) maximum: Option<f32>,
    pub(super) fields: Option<DiffusionScatteredFields>,
    pub(super) front: Option<ImageBuf>,
    pub(super) tiles: Tiles,
}
pub(super) struct Lease {
    slot: Arc<ReuseSlot>,
    serial: u64,
    keys: Keys,
}
impl Drop for Lease {
    fn drop(&mut self) {
        // A cancelled proof can leave a captured Front without a confirmed
        // scatter. It cannot serve a future request, so free it immediately.
        if let Ok(mut state) = self.slot.state.lock()
            && state.serial == self.serial
            && state.parked.is_none()
        {
            state.small = None;
        }
    }
}
fn small_bytes(small: &ImageBuf) -> usize {
    small.data.capacity() * std::mem::size_of::<spektrafilm_math::precision::Scalar>()
}
impl Lease {
    // A reference to this allocation must never outlive the prepass charge.
    // Move it to the prepaid passive owner, or drop it before proof begins.
    pub(super) fn capture_front(&self, small: ImageBuf) {
        let Some(key) = self.keys.camera else {
            return;
        };
        if (key.highlight && self.keys.maximum.is_none())
            || [small.width, small.height] != [key.grid[0], key.grid[1]]
            || small.data.len() != key.bytes() / 4
            || small.data.is_empty()
            || small_bytes(&small) + key.bytes() > self.slot.passive
            || !small.data.iter().all(|x| x.is_finite())
        {
            return;
        }
        if let Ok(mut state) = self.slot.state.lock()
            && !state.retired
            && state.serial == self.serial
        {
            // This move precedes parking. Charge the new owner now, even if
            // proof later fails and the release path only discards "small".
            state.trim_history(self.slot.passive - small_bytes(&small) - key.bytes());
            state.small = Some(small);
        }
    }
    /// Move completed immutable data, never memcpy it. Failure and a late
    /// generation cannot repopulate a cleared slot or displace newer results.
    pub(super) fn park(self, fields: DiffusionScatteredFields, mut tiles: Tiles) {
        let Ok(mut state) = self.slot.state.lock() else {
            return;
        };
        if state.retired || state.serial != self.serial {
            return;
        }
        if let Some(key) = self.keys.maximum
            && let Some(value) = fields.highlight_max_raw.filter(|v| v.is_finite() && *v >= 0.)
        {
            let i = state.maxima.iter().position(|e| e.is_none_or(|(k, _)| k == key))
                .unwrap_or(state.maxima.len() - 1);
            state.maxima[..=i].rotate_right(1);
            state.maxima[0] = Some((key, value));
        }
        let mut remaining = self.slot.passive;
        if let Some((_, key, _)) = state.spare.as_ref() {
            // Only a filter-off lease can own a spare. Neither a small
            // input nor a live camera field can share this allocation.
            debug_assert!(self.keys.camera.is_none() && state.small.is_none());
            remaining -= key.bytes();
        }
        let fields = if let Some(key) = self.keys.camera
            && key.matches(&fields)
            && key.bytes() <= remaining
        {
            remaining -= key.bytes();
            if let Some(small) = state.small.as_ref() {
                remaining -= small_bytes(small);
            }
            Some(fields)
        } else {
            state.small = None;
            None
        };
        // Preserve at least the most recent display cores before using
        // residual capacity for older fields. Never borrow a stage slot.
        let useful=tiles.values().map(|t|t.values.capacity()*4).sum::<usize>().min(8*MIB);
        remaining-=state.trim_history(remaining.saturating_sub(useful));
        prune(&mut tiles, remaining);
        state.parked = Some(Parked {
            keys: self.keys,
            fields,
            tiles,
        });
    }
}
fn prune(tiles: &mut Tiles, limit: usize) {
    let mut bytes = tiles.values().map(|v| v.values.capacity() * 4).sum::<usize>();
    while bytes > limit || tiles.len() > MAX_CACHE_ENTRIES {
        let Some(key) = tiles.iter().min_by_key(|(_, v)| v.touched).map(|(k, _)| *k) else {
            break;
        };
        if let Some(tile) = tiles.remove(&key) {
            bytes -= tile.values.capacity() * 4;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use spektrafilm_core::{pipeline::DiffusionScattered, profile::load_profile_by_name};

    fn fixture() -> (DetailConfig, Pipeline) {
        let mut c = super::super::tests::original_config(6144, 8192);
        c.original_patch_only = true;
        let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let film = load_profile_by_name(&data, &c.params.film_stock).unwrap();
        let paper = load_profile_by_name(&data, &c.params.paper_stock).unwrap();
        let mut runtime = c.params.preview_runtime_for_film(&film);
        runtime.camera.pixel_size_um_override = Some(35000. / 8192.);
        (c, Pipeline::new(film, paper, runtime).with_export_optics())
    }
    fn keys(c: &DetailConfig, pipe: &Pipeline) -> Keys {
        Keys::new(
            c,
            pipe,
            Stamp([1; 7]),
            [1; 32],
            [1024, 1024],
            1 << 20,
            [330, 322, 348],
            "gpu",
            128 << 20,
        )
        .unwrap()
    }
    fn fields(key: CameraKey) -> DiffusionScatteredFields {
        let [small_w, small_h, d] = key.grid;
        DiffusionScatteredFields {
            camera: Some(DiffusionScattered {
                small_w,
                small_h,
                d,
                p_s: key.mix,
                disk: None,
                crop: None,
                field: vec![0.25; key.bytes() / 4],
            }),
            enlarger: None,
            highlight_max_raw: key.highlight.then_some(10.),
        }
    }

    #[test]
    fn cold_comparison_never_reuses_other_arm_fields_or_final_tiles() {
        let (c,pipe)=fixture();
        let a=crate::preview_experiment::with_mask(31,||keys(&c,&pipe));
        let b=crate::preview_experiment::with_mask(63,||keys(&c,&pipe));
        assert_ne!(a.linear,b.linear);
        assert_ne!(a.camera.unwrap().scatter,b.camera.unwrap().scatter);
        let current=keys(&c,&pipe);
        assert_ne!(current.linear,b.linear);
        assert_ne!(current.camera.unwrap().scatter,b.camera.unwrap().scatter);
    }

    #[test]
    fn original_budget_changes_invalidate_front_and_field_precision() {
        let (mut c, pipe) = fixture();
        c.memory_budget_bytes = 512 * crate::detail::MIB;
        let large = keys(&c, &pipe);
        c.memory_budget_bytes = 384 * crate::detail::MIB;
        let small = keys(&c, &pipe);
        assert_ne!(large.camera.unwrap().front, small.camera.unwrap().front);
        assert_ne!(large.camera.unwrap().scatter, small.camera.unwrap().scatter);
        assert_ne!(large.linear, small.linear);
    }

    #[test]
    fn original_keys_keep_only_valid_prefixes_for_edits() {
        let (mut c, mut pipe) = fixture();
        let first = keys(&c, &pipe);
        let a = first.camera.unwrap();
        c.params.brightness_ev += 0.5;
        let brightness = keys(&c, &pipe);
        assert_eq!(brightness.linear, first.linear);
        assert_eq!(brightness.camera.unwrap().scatter, a.scatter);
        c.params.print_exposure_ev += 0.25;
        let print = keys(&c, &pipe);
        assert_ne!(print.linear, first.linear);
        assert_eq!(print.camera.unwrap().scatter, a.scatter);
        c.params.diffusion_strength = 1.42;
        pipe.params.camera.diffusion_filter.strength = 1.42;
        let strength = keys(&c, &pipe);
        assert_ne!(strength.linear, print.linear);
        assert_ne!(strength.camera.unwrap().mix.to_bits(), a.mix.to_bits());
        assert_eq!(strength.camera.unwrap().scatter, a.scatter);
        pipe.params.camera.diffusion_filter.halo_warmth = 0.25;
        let changed = keys(&c, &pipe).camera.unwrap();
        assert_ne!(changed.scatter, a.scatter);
        assert_eq!(changed.front, a.front);
        pipe.params.camera.diffusion_filter.spatial_scale = 2.;
        let resized = keys(&c, &pipe).camera.unwrap();
        assert_ne!(resized.front, a.front);
        pipe.params.enlarger.diffusion_filter.active = true;
        pipe.params.enlarger.diffusion_filter.filter_family = "black_pro_mist".into();
        assert!(keys(&c, &pipe).camera.is_none());
        pipe.params.enlarger.diffusion_filter.active = false;
        pipe.params.camera.diffusion_filter.strength = 0.;
        assert!(keys(&c, &pipe).camera.is_none());
    }

    #[test]
    fn original_keys_invalidate_source_grid_exposure_profile_seed_or_backend() {
        let (c, mut pipe) = fixture();
        let first = keys(&c, &pipe);
        let reject = |k: Keys| {
            assert_ne!(k.linear, first.linear);
            assert_ne!(k.camera.unwrap().front, first.camera.unwrap().front);
            assert_ne!(k.camera.unwrap().scatter, first.camera.unwrap().scatter);
        };
        let edits: &[fn(&mut DetailConfig)] = &[
            |v| v.source_revision.push('x'),
            |v| v.mapping_revision.push('y'),
            |v| v.data_revision.push('z'),
            |v| v.params.film_stock = "kodak_portra_160".into(),
            |v| v.params.film_exposure_ev += 0.2,
            |v| v.params.highlight_boost_ev += 0.5,
            |v| v.params.preview_metering.as_mut().unwrap().ev += 0.2,
            |v| v.params.seed += 1,
        ];
        for edit in edits {
            let mut changed = c.clone();
            edit(&mut changed);
            reject(keys(&changed, &pipe));
        }
        let changed = |stamp, prepass, pixels, adapter| {
            Keys::new(
                &c,
                &pipe,
                stamp,
                [1; 32],
                prepass,
                pixels,
                [330, 322, 348],
                adapter,
                128 << 20,
            )
            .unwrap()
        };
        reject(
            Keys::new(
                &c,
                &pipe,
                Stamp([1; 7]),
                [2; 32],
                [1024, 1024],
                1 << 20,
                [330, 322, 348],
                "gpu",
                128 << 20,
            )
            .unwrap(),
        );
        reject(changed(Stamp([2; 7]), [1024, 1024], 1 << 20, "gpu"));
        reject(changed(Stamp([1; 7]), [1023, 1024], 1 << 20, "gpu"));
        reject(changed(Stamp([1; 7]), [1024, 1024], 1 << 19, "gpu"));
        reject(changed(Stamp([1; 7]), [1024, 1024], 1 << 20, "other"));
        pipe.params.camera.pixel_size_um_override = Some(5.);
        reject(keys(&c, &pipe));
    }

    #[test]
    fn original_maximum_is_independent_of_camera_filter_but_bound_to_the_front() {
        let (mut c, mut pipe) = fixture();
        pipe.params.film_render.halation.boost_ev = 1.;
        let first = keys(&c, &pipe);
        assert!(first.maximum.is_some());
        assert!(first.camera.unwrap().highlight);
        c.params.diffusion_filter = "off".into();
        c.params.diffusion_size = 2.;
        c.params.print_exposure_ev += 0.25;
        c.params.brightness_ev -= 0.4;
        pipe.params.camera.diffusion_filter.active = false;
        let off = keys(&c, &pipe);
        assert!(off.camera.is_none());
        assert_eq!(first.maximum, off.maximum);
        let edits: &[fn(&mut DetailConfig)] = &[
            |v| v.source_revision.push('x'),
            |v| v.mapping_revision.push('y'),
            |v| v.data_revision.push('z'),
            |v| v.params.film_stock = "kodak_portra_160".into(),
            |v| v.params.film_exposure_ev += 0.2,
            |v| v.params.highlight_boost_ev += 0.5,
            |v| v.params.preview_metering.as_mut().unwrap().ev += 0.2,
            |v| v.params.seed += 1,
            |v| v.width -= 1,
        ];
        for edit in edits {
            let mut changed = c.clone();
            edit(&mut changed);
            assert_ne!(keys(&changed, &pipe).maximum, first.maximum);
        }
        let different = |stamp, assets, grid, pixels, adapter, binding| {
            Keys::new(&c, &pipe, stamp, assets, grid, pixels, [330, 322, 348], adapter, binding)
                .unwrap().maximum
        };
        let stamp = Stamp([1; 7]);
        assert_ne!(different(Stamp([2; 7]), [1;32], [1024,1024], 1<<20, "gpu", 128<<20), first.maximum);
        assert_ne!(different(stamp, [9;32], [1024,1024], 1<<20, "gpu", 128<<20), first.maximum);
        assert_ne!(different(stamp, [1;32], [1023,1024], 1<<20, "gpu", 128<<20), first.maximum);
        assert_ne!(different(stamp, [1;32], [1024,1024], 1<<19, "gpu", 128<<20), first.maximum);
        assert_ne!(different(stamp, [1;32], [1024,1024], 1<<20, "other", 128<<20), first.maximum);
        assert_ne!(different(stamp, [1;32], [1024,1024], 1<<20, "gpu", 64<<20), first.maximum);
        crate::preview_experiment::with_mask(0, || assert!(keys(&c, &pipe).maximum.is_none()));
        pipe.params.camera.pixel_size_um_override = Some(5.);
        assert_ne!(keys(&c, &pipe).maximum, first.maximum);
        pipe.params.film_render.halation.boost_ev = 0.;
        assert_eq!(keys(&c, &pipe).maximum, None);
    }

    #[test]
    fn original_maximum_and_highlighted_camera_survive_filter_toggle_only_after_proof() {
        let (mut c, mut pipe) = fixture();
        pipe.params.film_render.halation.boost_ev = 1.;
        let on = keys(&c, &pipe);
        let key = on.camera.unwrap();
        let slot = Arc::new(ReuseSlot::new(Path::new("fixture"), 48*MIB).unwrap());
        let (lease, cold) = slot.take(on, MIB).unwrap();
        assert!(cold.maximum.is_none());
        let field = fields(key);
        let ptr = field.camera.as_ref().unwrap().field.as_ptr();
        lease.park(field, Tiles::new());
        c.params.diffusion_filter = "off".into();
        pipe.params.camera.diffusion_filter.active = false;
        let off = keys(&c, &pipe);
        for _ in 0..2 {
            let (lease, warm) = slot.take(off, MIB).unwrap();
            assert_eq!(warm.maximum, Some(10.));
            assert!(warm.fields.is_none() && warm.front.is_none());
            lease.park(DiffusionScatteredFields {highlight_max_raw: Some(10.), ..Default::default()}, Tiles::new());
            let s = slot.state.lock().unwrap();
            assert!(s.spare.is_some() && s.small.is_none());
        }
        let (lease, warm) = slot.take(on, MIB).unwrap();
        assert_eq!(warm.maximum, Some(10.));
        assert_eq!(warm.fields.unwrap().camera.unwrap().field.as_ptr(), ptr);
        drop(lease);
        c.params.film_exposure_ev += 0.2;
        let edited = keys(&c, &pipe);
        let (late, cold) = slot.take(edited, MIB).unwrap();
        assert!(cold.maximum.is_none());
        let (invalid, _) = slot.take(edited, MIB).unwrap();
        late.park(DiffusionScatteredFields {highlight_max_raw:Some(99.), ..Default::default()}, Tiles::new());
        invalid.park(DiffusionScatteredFields {highlight_max_raw:Some(f32::NAN), ..Default::default()}, Tiles::new());
        let (expired, cold) = slot.take(edited, MIB).unwrap();
        assert!(cold.maximum.is_none());
        slot.retire().unwrap();
        expired.park(DiffusionScatteredFields {highlight_max_raw:Some(9.), ..Default::default()}, Tiles::new());
        let s = slot.state.lock().unwrap();
        assert!(s.spare.is_none() && s.maxima.iter().all(|entry|entry.is_none()));
    }

    #[test]
    fn original_cache_moves_the_field_and_bounds_actual_capacity() {
        let (mut c, mut pipe) = fixture();
        let first = keys(&c, &pipe);
        let root = Path::new("fixture");
        assert!(ReuseSlot::new(root, 0).is_none());
        assert!(ReuseSlot::new(root, 49 * MIB).is_none());
        let slot = Arc::new(ReuseSlot::new(root, 8 * MIB).unwrap());
        assert!(slot.spectral.is_none());
        assert!(!slot.matches(Path::new("other"), 8 * MIB));
        let (owner, cold) = slot.take(first, 32 * MIB).unwrap();
        assert!(cold.fields.is_none());
        let field = fields(first.camera.unwrap());
        let allocation = field.camera.as_ref().unwrap().field.as_ptr();
        owner.capture_front(ImageBuf::new(1, 1)); // wrong grid
        let mut tiles = Tiles::new();
        tiles.insert(
            Rect { x: 0, y: 0, w: 1, h: 1 },
            CachedTile {
                values: Vec::with_capacity(2 * MIB),
                touched: 1,
            },
        );
        owner.park(field, tiles);
        c.params.diffusion_strength = 1.42;
        pipe.params.camera.diffusion_filter.strength = 1.42;
        let next = keys(&c, &pipe);
        let (owner, warm) = slot.take(next, 32 * MIB).unwrap();
        let mut field = warm.fields.unwrap();
        assert_eq!(field.camera.as_ref().unwrap().field.as_ptr(), allocation);
        assert_eq!(
            field.camera.as_ref().unwrap().p_s.to_bits(),
            next.camera.unwrap().mix.to_bits()
        );
        assert!(warm.front.is_none() && warm.tiles.is_empty());
        field.camera.as_mut().unwrap().field.pop();
        owner.park(field, Tiles::new());
        assert!(slot.take(next, 32 * MIB).unwrap().1.fields.is_none());
    }

    #[test]
    fn original_alternating_camera_fields_move_without_aliasing_or_overcommit() {
        let (mut c,pipe)=fixture();
        let a=keys(&c,&pipe);
        c.params.film_exposure_ev+=0.25;
        let b=keys(&c,&pipe);
        assert_ne!(a.camera.unwrap().scatter,b.camera.unwrap().scatter);
        let slot=Arc::new(ReuseSlot::new(Path::new("fixture"),48*MIB).unwrap());
        let (save_a,_)=slot.take(a,MIB).unwrap();
        let first=fields(a.camera.unwrap());
        let ptr=first.camera.as_ref().unwrap().field.as_ptr();
        save_a.park(first,Tiles::new());
        let (save_b,miss)=slot.take(b,MIB).unwrap();
        assert!(miss.fields.is_none());
        save_b.park(fields(b.camera.unwrap()),Tiles::new());
        {
            let state=slot.state.lock().unwrap();
            assert_eq!(state.history.len(),1);
            let held=state.history.iter().map(|(k,_)|k.bytes()).sum::<usize>();
            assert!(held+b.camera.unwrap().bytes()<=slot.passive);
        }
        let (back,hit)=slot.take(a,MIB).unwrap();
        let again=hit.fields.unwrap();
        assert_eq!(again.camera.as_ref().unwrap().field.as_ptr(),ptr);
        assert!(hit.front.is_none() && hit.tiles.is_empty());
        back.park(again,Tiles::new());
        c.source_revision.push('!');
        assert!(slot.take(keys(&c,&pipe),MIB).unwrap().1.fields.is_none());
        {
            let mut state=slot.state.lock().unwrap();
            assert_eq!(state.trim_history(1),0);
            assert!(state.history.is_empty());
        }
        slot.retire().unwrap();
        assert!(slot.state.lock().unwrap().history.is_empty());
    }

    #[test]
    fn original_late_retire_and_cancelled_proof_cannot_resurrect_arrays() {
        let (c, pipe) = fixture();
        let k = keys(&c, &pipe);
        let slot = Arc::new(ReuseSlot::new(Path::new("fixture"), 48 * MIB).unwrap());
        let [w, h, _] = k.camera.unwrap().grid;
        let (aborted, _) = slot.take(k, MIB).unwrap();
        aborted.capture_front(ImageBuf::new(w, h));
        assert!(slot.state.lock().unwrap().small.is_some());
        drop(aborted);
        assert!(slot.state.lock().unwrap().small.is_none());
        let (old, _) = slot.take(k, MIB).unwrap();
        old.capture_front(ImageBuf::new(w, h));
        // Aborted proof has no matching published scatter and no usable front.
        let (new, cold) = slot.take(k, MIB).unwrap();
        assert!(cold.fields.is_none() && cold.front.is_none());
        old.park(fields(k.camera.unwrap()), Tiles::new());
        assert!(slot.state.lock().unwrap().parked.is_none());
        new.capture_front(ImageBuf::new(w, h));
        assert!(slot.state.lock().unwrap().small.is_some());
        slot.retire().unwrap();
        new.park(fields(k.camera.unwrap()), Tiles::new());
        let state = slot.state.lock().unwrap();
        assert!(state.retired && state.parked.is_none() && state.small.is_none());
        assert!(!slot.spectral.as_ref().unwrap().stats().enabled);
        drop(state);
        assert!(slot.take(k, MIB).is_none());
    }

    #[test]
    fn original_linear_replay_prunes_before_transfer_and_keeps_latest() {
        let (c, pipe) = fixture();
        let k = keys(&c, &pipe);
        let slot = Arc::new(ReuseSlot::new(Path::new("fixture"), 8 * MIB).unwrap());
        let (owner, _) = slot.take(k, MIB).unwrap();
        let mut tiles = Tiles::new();
        for i in 0..4 {
            tiles.insert(
                Rect { x: i, y: 0, w: 1, h: 1 },
                CachedTile {
                    values: vec![0.2; 3],
                    touched: i as u64,
                },
            );
        }
        owner.park(DiffusionScatteredFields::default(), tiles);
        let (_, restored) = slot.take(k, 24).unwrap();
        assert_eq!(restored.tiles.keys().map(|r| r.x).collect::<Vec<_>>(), vec![2, 3]);
    }
}
