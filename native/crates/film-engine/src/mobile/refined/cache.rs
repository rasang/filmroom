//! A single passive lease per engine. A render takes ownership and charges the
//! candidate to its active plan. Never wait for a GPU fence under the mutex.
use super::*;
#[cfg(feature="adreno-gpu")]
use spektrafilm_gpu::wgpu_backend::{PreviewNegative, WgpuBackend};

pub(crate) const MAX_CACHE_BYTES: u64 = 27 << 20;
const OVERHEAD: u64 = 64 << 10;

#[derive(Default)]
pub(crate) struct Cache {
    budget: u64,
    epoch: u64,
    #[cfg(feature="adreno-gpu")]
    entry: Option<Entry>,
}

impl Cache {
    pub fn configure(&mut self, bytes: u64) {
        if bytes != self.budget || bytes == 0 {
            self.invalidate();
            self.budget = bytes;
        }
    }
    pub fn cancel_pending(&mut self) { self.epoch = self.epoch.wrapping_add(1); }
    pub fn invalidate(&mut self) {
        self.cancel_pending();
        #[cfg(feature="adreno-gpu")]
        { self.entry = None; }
    }
}

#[cfg(feature="adreno-gpu")]
struct Entry {
    key: [u8; 32],
    print_ev: u64,
    brightness_ev: u64,
    value: Value,
}

#[cfg(feature="adreno-gpu")]
pub(super) enum Value {
    Negative(PreviewNegative),
    // Raw RGB before output-space conversion and f64 brightness. Never
    // reconstruct clipped values by dividing an already exposed bitmap.
    Linear(Vec<f32>),
}

#[cfg(feature="adreno-gpu")]
impl Value {
    fn bytes(&self) -> u64 {
        match self {
            Self::Negative(planes) => planes.bytes(),
            Self::Linear(data) => data.capacity() as u64 * 4,
        }
    }
}

#[cfg(feature="adreno-gpu")]
#[derive(Default)]
pub(super) struct Ticket {
    epoch: u64,
    key: [u8; 32],
    pub reserve: u64,
    pub negative_bytes: u64,
    pub prefer_linear: bool,
    pub prior: Option<Value>,
}

#[cfg(feature="adreno-gpu")]
impl Ticket {
    pub fn mode(&self) -> &'static str {
        match self.prior {
            Some(Value::Negative(_)) => "negative",
            Some(Value::Linear(_)) => "brightness",
            None if self.reserve > 0 => "miss",
            None => "off",
        }
    }

    pub fn publish(&self, engine: &Engine, generation: u64, params: &MobileParams,
        candidate: Option<Value>) -> u64 {
        let Some(value) = candidate else {return 0};
        let bytes = value.bytes() + OVERHEAD;
        if bytes > self.reserve { return 0; }
        let Ok(mut cache) = engine.refined_cache.lock() else {return 0};
        if cache.epoch != self.epoch || bytes > cache.budget
            || engine.destroyed.load(Ordering::Acquire)
            || engine.cancel_generation.load(Ordering::Acquire) != generation {return 0;}
        cache.entry = Some(Entry {key:self.key, print_ev:params.print_exposure_ev.to_bits(),
            brightness_ev:params.brightness_ev.to_bits(), value});
        bytes
    }
}

#[cfg(feature="adreno-gpu")]
fn key(input: &[f32], width: u32, height: u32, params: &MobileParams,
    layout: &plan::Layout, halo: u32, adapter: &str) -> Option<[u8; 32]> {
    use sha2::{Digest, Sha256};
    // Restrict the exemption to these two controls. In particular do not
    // normalize film EV, metering, stock, seed, development, DIR, or optics.
    // Asset changes synchronously invalidate the cache in refresh_cache_revision.
    let mut prefix = params.clone();
    prefix.brightness_ev = 0.;
    prefix.print_exposure_ev = 0.;
    prefix.memory_budget_mi_b = 0;
    let t = &layout.tile;
    let settings = serde_json::to_vec(&("refined-postgrain-v1", adapter,
        spektrafilm_gpu::RESIDENT_APPROXIMATION_VERSION, width, height, halo,
        t.width, t.rows, &prefix)).ok()?;
    let mut fingerprint = Sha256::new();
    fingerprint.update(settings);
    fingerprint.update(bytemuck::cast_slice::<f32,u8>(input));
    Some(fingerprint.finalize().into())
}

#[cfg(feature="adreno-gpu")]
#[allow(clippy::too_many_arguments)]
pub(super) fn acquire(engine: &Engine, gpu: &WgpuBackend, params: &MobileParams,
    input: &[f32], width: u32, height: u32, layout: &plan::Layout,
    halo: u32, allow_negative: bool) -> Ticket {
    let (epoch, lease, entry) = {
        let Ok(mut cache) = engine.refined_cache.lock() else {return Ticket::default()};
        (cache.epoch, cache.budget, cache.entry.take())
    };
    if cfg!(feature="resource-audit") || lease == 0 || params.preview_source.is_none()
        || params.zoom_refinement_edge.is_some() || params.pre_imaging.is_some() {
        return Ticket::default();
    }
    let room = lease.min((u64::from(params.memory_budget_mi_b) << 20)
        .saturating_sub(layout.tile.estimated_bytes));
    let linear_bytes = input.len() as u64 * 4;
    if room < linear_bytes + OVERHEAD {return Ticket::default();}
    let Some(key) = key(input,width,height,params,layout,halo,gpu.adapter_name()) else {
        return Ticket::default();
    };
    let planes = layout.expanded_pixels * 12;
    let negative_bytes = if allow_negative && layout.count <= 256 && planes + OVERHEAD <= room {
        planes
    } else {0};
    let mut ticket = Ticket {epoch, key, reserve:linear_bytes + OVERHEAD, negative_bytes,
        prefer_linear:negative_bytes == 0, prior:None};
    if let Some(entry) = entry.filter(|e| e.key == key) {
        let same_print = entry.print_ev == params.print_exposure_ev.to_bits();
        let changed_brightness = entry.brightness_ev != params.brightness_ev.to_bits();
        match entry.value {
            Value::Linear(data) if same_print && data.len() == input.len() => {
                ticket.prefer_linear = true;
                ticket.prior = Some(Value::Linear(data));
            }
            Value::Negative(negative) if gpu.can_replay_preview(&negative, layout.count, negative_bytes) => {
                // Switch cache level only on a brightness-only edit. Drop the
                // GPU planes before allocating a second full-size surface.
                ticket.prefer_linear = same_print && changed_brightness;
                ticket.prior = Some(Value::Negative(negative));
            }
            _ => {}
        }
    }
    if !ticket.prefer_linear || matches!(ticket.prior, Some(Value::Negative(_))) {
        ticket.reserve = negative_bytes + OVERHEAD;
    }
    ticket
}

#[cfg(all(test, feature="adreno-gpu"))]
mod tests {
    use super::*;
    fn params() -> MobileParams {
        let mut p = MobileParams::default();
        p.use_gpu = true;
        p.memory_budget_mi_b = 512;
        p.preview_source = Some(PreviewSourceIdentity {
            source_revision: "fixture".into(), mapping_revision: "grid".into(), data_revision: "v1".into(),
        });
        p
    }
    #[test]
    fn negative_identity_is_conservative_except_print_and_display_exposure() {
        let p = params();
        let layout = plan::Layout::choose(crate::gpu_export::tile_plan(17,13,3,512,128<<20,0).unwrap(),17,13,3,true);
        let input = vec![0.125; 17*13*3];
        let id = |values:&[f32], settings:&MobileParams| key(values,17,13,settings,&layout,3,"fixture").unwrap();
        let expected = id(&input, &p);
        let mut adjusted = p.clone();
        adjusted.print_exposure_ev = 0.25;
        adjusted.brightness_ev = -1.5;
        assert_eq!(id(&input,&adjusted),expected);
        let changes: &[fn(&mut MobileParams)] = &[
            |s| s.film_exposure_ev = 1., |s| s.auto_exposure = true, |s| s.seed += 1,
            |s| s.grain_amount = 0., |s| s.dir_amount = 0., |s| s.halation_amount = 0.,
            |s| s.diffusion_filter = "glimmerglass".into(), |s| s.film_stock = "kodak_doublex".into(),
            |s| s.preview_source.as_mut().unwrap().mapping_revision.push('2'),
            |s| s.preview_source.as_mut().unwrap().data_revision.push('2'),
            |s| s.preview_source.as_mut().unwrap().source_revision.push('2'),
        ];
        for change in changes {
            let mut other = adjusted.clone();
            change(&mut other);
            assert_ne!(id(&input,&other),expected);
        }
        let mut changed = input.clone();
        changed[7] = f32::from_bits(changed[7].to_bits()+1);
        assert_ne!(id(&changed,&p),expected);
        assert_ne!(key(&input,17,13,&p,&layout,4,"fixture").unwrap(),expected);
        assert_ne!(key(&input,17,13,&p,&layout,3,"other").unwrap(),expected);
    }

    #[test]
    fn an_old_frame_cannot_publish_after_trim_regrant_or_cancel() {
        let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id = create(data.to_str().unwrap()).unwrap();
        let engine = get(id).unwrap();
        assert!(set_refined_cache_budget(id, MAX_CACHE_BYTES+1).is_err());
        let candidate = || Some(Value::Linear(vec![0.;12]));
        let ticket = || Ticket {epoch:engine.refined_cache.lock().unwrap().epoch,
            reserve:OVERHEAD+48,..Default::default()};
        set_refined_cache_budget(id,MAX_CACHE_BYTES).unwrap();
        let first=ticket();
        set_refined_cache_budget(id,0).unwrap();
        set_refined_cache_budget(id,MAX_CACHE_BYTES).unwrap();
        assert_eq!(first.publish(&engine,0,&params(),candidate()),0);
        let second=ticket();
        cancel(id);
        assert_eq!(second.publish(&engine,0,&params(),candidate()),0);
        assert_eq!(ticket().publish(&engine,1,&params(),candidate()),OVERHEAD+48);
        destroy(id);
        assert!(engine.refined_cache.lock().unwrap().entry.is_none());
    }

    #[test]
    #[ignore="Explicit Vulkan replay, run with FILMROOM_REQUIRE_GPU_SMOKE=1"]
    fn actual_refined_replay_matches_cold_with_camera_diffusion_and_hdr() {
        assert_eq!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"));
        let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id = create(data.to_str().unwrap()).unwrap();
        let engine = get(id).unwrap();
        let lock = engine.render_lock.lock().unwrap();
        let (w,h) = (1152u32,1536u32);
        let input:Vec<_>=(0..w*h*3).map(|i|match i%503 {
            17=>-0.4, 3=>3.2, 42=>-0., _=>0.001+((i*17+i/w)%691) as f32/675.
        }).collect();
        let draw = |p:&MobileParams| {
            let frame=render(&engine,0,&input,w,h,p,u64::from(w)*u64::from(h)*16).unwrap();
            let plan=frame.refined_plan.unwrap();
            assert!(plan.estimated_peak_bytes<=u64::from(p.memory_budget_mi_b)<<20);
            assert!(frame.preview_cache.retained_bytes<=plan.cache_reserve_bytes);
            assert_eq!(frame.gpu.cpu_fallbacks,0);
            eprintln!("replay mode={} batches={} keyUs={} elapsedMs={:.2} retained={}",
                plan.cache_mode,frame.gpu.gpu_batches,plan.key_us,frame.elapsed_ms,frame.preview_cache.retained_bytes);
            frame
        };
        let equal=|cached:&RenderOutput, reference:&RenderOutput| {
            assert_eq!(cached.pixels.len(),reference.pixels.len());
            let diff=cached.pixels.iter().zip(&reference.pixels)
                .position(|(x,y)|x.to_bits()!=y.to_bits());
            assert_eq!(diff,None);
            assert!(linear_srgb_to_rgba8(&cached.pixels)==linear_srgb_to_rgba8(&reference.pixels));
        };
        for mist in [false,true] {
            let mut p=params();
            if mist {
                p.diffusion_filter="black_pro_mist".into();
                p.diffusion_strength=0.75;
                p.output_gamut=false;
                p.output_color_space="Display P3".into();
                p.highlight_boost_ev=0.6;
            } else { p.memory_budget_mi_b=508; }
            p.auto_exposure=true;
            p.preview_metering=Some(PreviewMetering {
                algorithm:PREVIEW_METERING_ALGORITHM.into(),source_revision:"fixture".into(),
                mapping_revision:"meter".into(),data_revision:"v1".into(),owner:"test".into(),
                method:p.metering.clone(),width:192,height:256,ev:0.45,
            });
            set_refined_cache_budget(id,MAX_CACHE_BYTES).unwrap();
            let base=draw(&p);
            assert_eq!(base.refined_plan.unwrap().cache_mode,"miss");
            p.print_exposure_ev=0.75;
            let print=draw(&p);
            let metrics=print.refined_plan.unwrap();
            assert_eq!(metrics.cache_mode,"negative");
            assert_eq!(metrics.grain_us+metrics.halation_us+metrics.dir_us,0);
            assert!(print.gpu.gpu_batches < base.gpu.gpu_batches);
            assert!(base.pixels != print.pixels);
            drop(base);
            p.brightness_ev=0.25;
            assert_eq!(draw(&p).refined_plan.unwrap().cache_mode,"negative");
            p.brightness_ev= -0.9;
            let bright=draw(&p);
            assert_eq!(bright.refined_plan.unwrap().cache_mode,"brightness");
            assert_eq!(bright.gpu.gpu_batches,0);
            set_refined_cache_budget(id,0).unwrap();
            equal(&bright,&draw(&p));
            p.brightness_ev=0.;
            equal(&print,&draw(&p));
        }
        drop(lock);
        destroy(id);
    }
}
