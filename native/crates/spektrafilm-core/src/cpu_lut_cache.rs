//! Optional, engine-owned cache for the two CPU spectral integrations.
//! Images and per-pixel effects stay outside these grids. Each 33³ PCHIP
//! table uses 5,022,816 bytes in f64, with room in its slot for metadata.
use spektrafilm_math::pchip3d::PreparedPchip3d;
use std::sync::{Arc, Mutex};

const SLOT: u64 = 5 * 1024 * 1024;
pub const CPU_LUT_BUDGET_BYTES: u64 = 2 * SLOT;

#[derive(Default)]
pub struct CpuLutCache(Mutex<State>);

#[derive(Default)]
struct State {
    epoch: u64,
    slots: usize,
    tables: [Option<Entry>; 2],
}

struct Entry {
    key: Vec<u64>,
    table: Arc<PreparedPchip3d>,
}

#[derive(Clone, Copy)]
pub(crate) enum Stage {
    Scan = 0,
    Print = 1,
}

#[derive(Clone, Copy, Default)]
pub(crate) struct Frame<'a>(Option<(&'a CpuLutCache, u64, usize)>);

impl CpuLutCache {
    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.0.lock().unwrap_or_else(|poison| {
            let mut s = poison.into_inner();
            s.epoch = s.epoch.wrapping_add(1);
            s.tables = [None, None];
            s.slots = 0;
            self.0.clear_poison();
            s
        })
    }

    /// One slot favors the scanner, whose inputs change less frequently.
    pub fn configure(&self, bytes: u64) {
        let mut s = self.state();
        s.epoch = s.epoch.wrapping_add(1);
        let slots = (bytes.min(CPU_LUT_BUDGET_BYTES) / SLOT) as usize;
        s.slots = slots;
        s.tables[slots..].fill_with(|| None);
    }

    pub fn clear(&self) {
        let mut s = self.state();
        s.epoch = s.epoch.wrapping_add(1);
        s.tables = [None, None];
    }

    pub fn cancel_pending(&self) {
        let mut s = self.state();
        s.epoch = s.epoch.wrapping_add(1);
    }

    /// Conservative charge for retained entries, including keys and overhead.
    pub fn retained_bytes(&self) -> u64 {
        self.state().tables.iter().flatten().count() as u64 * SLOT
    }

    pub(crate) fn frame(&self) -> Frame<'_> {
        let s = self.state();
        Frame(Some((self, s.epoch, s.slots)))
    }
}

impl Frame<'_> {
    /// Compare the actual sampled spectral arguments by bits, including slice
    /// boundaries. A table borrowed by a running frame replaces its normal
    /// active working allocation. No lock is held during build or interpolation.
    pub(crate) fn prepare(
        self,
        stage: Stage,
        steps: usize,
        inputs: &[&[f64]],
        build: impl FnOnce() -> PreparedPchip3d,
    ) -> Arc<PreparedPchip3d> {
        let index = stage as usize;
        let Some((cache, epoch, slots)) = self.0 else {
            return Arc::new(build());
        };
        if steps != 33 || index >= slots || inputs.iter().map(|v| v.len()).sum::<usize>() > 4096 {
            return Arc::new(build());
        }
        let mut key = Vec::with_capacity(inputs.iter().map(|v| 1 + v.len()).sum());
        for slice in inputs {
            key.push(slice.len() as u64);
            for x in *slice {
                // Missing wavelengths are NaNs in valid profiles. Keep their
                // bits and validate the computed table before publication.
                key.push(x.to_bits());
            }
        }
        {
            let s = cache.state();
            if let Some(hit) = &s.tables[index] {
                if hit.key == key {
                    return hit.table.clone();
                }
            }
        }
        let table = Arc::new(build());
        let buffers = [
            &table.lut,
            &table.slope_x,
            &table.slope_y,
            &table.slope_z,
            &table.cell_min,
            &table.cell_max,
        ];
        let charge = (buffers.iter().map(|v| v.capacity()).sum::<usize>() + key.capacity()) as u64
            * 8
            + 4096;
        if charge <= SLOT && buffers.iter().all(|v| v.iter().all(|x| x.is_finite())) {
            let mut s = cache.state();
            if s.epoch == epoch && index < s.slots {
                s.tables[index] = Some(Entry {
                    key,
                    table: table.clone(),
                });
            }
        }
        table
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use spektrafilm_math::pchip3d::prepare_pchip_3d;

    fn grid() -> PreparedPchip3d {
        prepare_pchip_3d(vec![0.25; 33 * 33 * 33 * 3], 33)
    }

    #[test]
    fn exact_keys_admission_and_pressure() {
        let cache = CpuLutCache::default();
        cache.configure(SLOT);
        let f = cache.frame();
        let a = f.prepare(Stage::Scan, 33, &[&[f64::NAN, 0.0]], grid);
        let b = f.prepare(Stage::Scan, 33, &[&[f64::NAN, 0.0]], || panic!("miss"));
        assert!(Arc::ptr_eq(&a, &b));
        let c = f.prepare(Stage::Scan, 33, &[&[f64::NAN, -0.0]], grid);
        assert!(!Arc::ptr_eq(&a, &c));
        let d = f.prepare(Stage::Scan, 33, &[&[f64::NAN], &[-0.0]], grid);
        assert!(!Arc::ptr_eq(&c, &d));
        f.prepare(Stage::Print, 33, &[&[1.]], grid);
        assert_eq!(cache.retained_bytes(), SLOT);
        cache.configure(CPU_LUT_BUDGET_BYTES);
        cache.frame().prepare(Stage::Print, 33, &[&[1.]], grid);
        assert_eq!(cache.retained_bytes(), CPU_LUT_BUDGET_BYTES);
        cache.configure(SLOT);
        assert_eq!(cache.retained_bytes(), SLOT);
        cache.configure(0);
        cache.configure(CPU_LUT_BUDGET_BYTES);
        f.prepare(Stage::Scan, 33, &[&[2.]], grid);
        assert_eq!(cache.retained_bytes(), 0);
        cache.frame().prepare(Stage::Scan, 33, &[&[2.]], || {
            cache.cancel_pending();
            grid()
        });
        cache.frame().prepare(Stage::Scan, 33, &[&[3.]], || {
            let mut result = grid();
            result.lut[0] = f64::NAN;
            result
        });
        assert_eq!(cache.retained_bytes(), 0);
    }

    #[test]
    fn pressure_recovers_poisoned_cache() {
        let cache = CpuLutCache::default();
        cache.configure(CPU_LUT_BUDGET_BYTES);
        cache.frame().prepare(Stage::Scan, 33, &[&[0.]], grid);
        let _ = std::panic::catch_unwind(|| {
            let _s = cache.0.lock().unwrap();
            panic!("poison test");
        });
        cache.configure(0);
        assert_eq!(cache.retained_bytes(), 0);
        assert!(!cache.0.is_poisoned());
    }

    #[test]
    fn cpu_preview_matches_uncached_with_spatial_effects() {
        use crate::{params::RuntimeParams, pipeline::Pipeline, profile::load_profile_by_name};
        use spektrafilm_math::{image::ImageBuf, precision::from_f64};
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let mut params = RuntimeParams::default();
        params.settings.use_enlarger_lut = true;
        params.settings.use_scanner_lut = true;
        params.settings.lut_resolution = 33;
        params.film_render.halation.active = true;
        params.film_render.grain.active = true;
        params.film_render.grain.seed = 42;
        params.scanner.unsharp_mask = [0.7, 0.2];
        let mut pipeline = Pipeline::new_with_spectral(
            load_profile_by_name(&dir, "kodak_portra_400").unwrap(),
            load_profile_by_name(&dir, "kodak_portra_endura").unwrap(),
            params,
            &dir,
        )
        .unwrap();
        let cache = CpuLutCache::default();
        cache.configure(CPU_LUT_BUDGET_BYTES);
        let backend = spektrafilm_gpu::cpu_backend::CpuBackend;
        let render = |p: &Pipeline, seed: usize| {
            let image = ImageBuf::from_data(
                32,
                24,
                (0..32 * 24 * 3)
                    .map(|k| from_f64(((k * seed) % 257) as f64 / 256.))
                    .collect(),
            );
            let cold = p.process(image.clone(), &backend);
            let cached = p.process_with_cpu_lut_cache(image, &backend, &cache);
            assert_eq!(cold.data, cached.data);
        };
        render(&pipeline, 37);
        assert_eq!(cache.retained_bytes(), CPU_LUT_BUDGET_BYTES);
        let table = |stage: Stage| {
            cache.state().tables[stage as usize]
                .as_ref()
                .unwrap()
                .table
                .clone()
        };
        let scan = table(Stage::Scan);
        let print = table(Stage::Print);
        pipeline.params.enlarger.print_exposure = 1.5;
        render(&pipeline, 43);
        assert!(Arc::ptr_eq(&scan, &table(Stage::Scan)));
        assert!(Arc::ptr_eq(&print, &table(Stage::Print)));
        pipeline.params.film_render.grain.density_min[0] += 0.05;
        render(&pipeline, 43);
        assert!(Arc::ptr_eq(&scan, &table(Stage::Scan)));
        assert!(!Arc::ptr_eq(&print, &table(Stage::Print)));
        cache.clear();
        assert_eq!(cache.retained_bytes(), 0);
    }
}
