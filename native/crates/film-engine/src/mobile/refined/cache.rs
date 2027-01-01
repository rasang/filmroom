//! One pressure-revocable lease per engine. A frame owns its surfaces exclusively.
//! No GPU or filesystem operation runs under the cache lock.
use super::*;
#[cfg(feature="adreno-gpu")]
use spektrafilm_gpu::wgpu_backend::{PreviewNegative, WgpuBackend};
#[cfg(feature="adreno-gpu")]
use super::optics::{Optics,OpticsKey};

pub(crate) const MAX_CACHE_BYTES: u64 = 104 << 20;
const ORDINARY_MAX: u64 = 52 << 20;
pub(super) const OVERHEAD: u64 = 64 << 10;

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
    value: Surfaces,
}

/// Linear RGB belongs to a particular print. Density can serve the next
/// print. The camera field has its own narrower key checked on consumption.
#[cfg(feature="adreno-gpu")]
#[derive(Default)]
pub(super) struct Surfaces {
    pub negative: Option<PreviewNegative>,
    pub linear: Option<Vec<f32>>,
    pub optics: Option<Optics>,
}

#[cfg(feature="adreno-gpu")]
#[derive(Default)]
pub(super) struct Ticket {
    epoch: u64,
    key: [u8; 32],
    pub reserve: u64,
    pub negative_bytes: u64,
    pub linear_bytes: u64,
    pub optics_bytes: u64,
    pub optics_key: Option<OpticsKey>,
    pub prior: Surfaces,
    // Owned workspace, never a cache hit. This replaces the full-frame
    // output allocation already charged to the active render.
    pub workspace: Option<Vec<f32>>,
}

#[cfg(feature="adreno-gpu")]
impl Ticket {
    pub fn mode(&self) -> &'static str {
        if self.prior.linear.is_some() { "brightness" }
        else if self.prior.negative.is_some() { "negative" }
        else if self.reserve > 0 { "miss" }
        else { "off" }
    }

    pub fn publish(&self, engine:&Engine, generation:u64, params:&MobileParams, value:Surfaces) -> u64 {
        let neg = value.negative.as_ref().map_or(0, PreviewNegative::bytes);
        let linear = value.linear.as_ref().map_or(0, |d| d.capacity() as u64*4);
        let field = value.optics.as_ref().map_or(0, Optics::bytes);
        if neg > self.negative_bytes || linear > self.linear_bytes || field > self.optics_bytes {return 0;}
        let bytes = neg + linear + field + OVERHEAD;
        if bytes == OVERHEAD || bytes > self.reserve {return 0;}
        let Ok(mut cache) = engine.refined_cache.lock() else {return 0};
        if cache.epoch != self.epoch || bytes > cache.budget
            || engine.destroyed.load(Ordering::Acquire)
            || engine.cancel_generation.load(Ordering::Acquire) != generation {return 0;}
        cache.entry = Some(Entry {key:self.key, print_ev:params.print_exposure_ev.to_bits(), value});
        bytes
    }
}

#[cfg(feature="adreno-gpu")]
fn input_digest(input:&[f32])->[u8;32] {
    use sha2::{Digest,Sha256};
    let bytes = bytemuck::cast_slice::<f32,u8>(input);
    if input.len() < 3 * 512 * 1024 { return Sha256::digest(bytes).into(); }
    image_identity(bytes, Bands::for_pixels(input.len()/3))
}

// Process-local preview cache only. Bind every input byte, including signed
// zeros, without relying on the lifetime of a Kotlin token or native pointer.
// The six ordered partitions are identical even on the serial fallback.
#[cfg(feature="adreno-gpu")]
fn image_identity(bytes:&[u8], bands:Bands)->[u8;32] {
    use sha2::{Digest,Sha256};
    let mut hashes=[[0u8;32];6];
    let n = hashes.len();
    let parts = hashes.iter_mut().enumerate().map(|(i,dst)| {
        let range = bytes.len()*i/n..bytes.len()*(i+1)/n;
        (&bytes[range], dst)
    }).collect();
    bands.run_many(parts, |(src,dst)| *dst=Sha256::digest(src).into());
    let mut key=Sha256::new();
    key.update(b"refined-image-strips-v2");
    key.update((bytes.len() as u64).to_le_bytes());
    key.update(hashes.as_flattened());
    key.finalize().into()
}

#[cfg(feature="adreno-gpu")]
fn key(digest:[u8;32], width:u32, height:u32, params:&MobileParams,
    layout:&plan::Layout, prepass:&plan::Layout, halo:u32, adapter:&str) -> Option<[u8; 32]> {
    use sha2::{Digest,Sha256};
    // Asset changes also retire the cache synchronously in refresh_cache_revision.
    let mut prefix = params.clone();
    prefix.brightness_ev = 0.;
    prefix.print_exposure_ev = 0.;
    prefix.memory_budget_mi_b = 0;
    let t = &layout.tile;
    let settings = serde_json::to_vec(&("refined-postgrain-v2",adapter,
        spektrafilm_gpu::RESIDENT_APPROXIMATION_VERSION,width,height,halo,
        t.width,t.rows,prepass.tile.width,prepass.tile.rows,&prefix,digest)).ok()?;
    Some(Sha256::digest(settings).into())
}

// A new grid can make a previously skipped plane just small enough to
// fit. Claim it only if it does not crowd out a formerly available hit.
#[cfg(feature="adreno-gpu")]
fn replay_sizes(room:u64, original:Option<u64>, planes:u64, full:u64, optics:u64)->[u64;3] {
    let fit=|bytes:u64| {
        let negative=if bytes<=room {bytes} else {0};
        let left=room-negative;
        let linear=if full<=left {full} else {0};
        [negative,linear,if optics<=left-linear {optics} else {0}]
    };
    let next=fit(planes);
    let prior=fit(original.unwrap_or(0));
    if next[1]<prior[1] || next[2]<prior[2] {
        // The alternative never has more expanded pixels than the original.
        [next[0].min(prior[0]),prior[1],prior[2]]
    } else {next}
}

#[cfg(feature="adreno-gpu")]
#[allow(clippy::too_many_arguments)]
pub(super) fn acquire(engine:&Engine, gpu:&WgpuBackend, params:&MobileParams,
    input:&[f32], width:u32, height:u32, plan:&plan::Stages, pipe:&Pipeline,
    allow_negative:bool) -> Ticket {
    let (epoch, lease) = {
        let Ok(cache) = engine.refined_cache.lock() else {return Ticket::default()};
        (cache.epoch, cache.budget)
    };
    let cap = match params.zoom_refinement_edge {
        None => ORDINARY_MAX,
        Some(2048) => MAX_CACHE_BYTES,
        _ => return Ticket::default(),
    };
    if cfg!(feature="resource-audit") || lease == 0 || params.preview_source.is_none()
        || params.pre_imaging.is_some() {return Ticket::default();}
    let budget = u64::from(params.memory_budget_mi_b) << 20;
    // No negative or linear buffer survives into a new optical prepass. The
    // main GPU pass needs only the negative. Linear allocation follows its
    // final fence and destruction of the scratch scope.
    let room = lease.min(cap).min(budget.saturating_sub(plan.finish_base));
    if room <= OVERHEAD || budget.saturating_sub(plan.main_base)<OVERHEAD {return Ticket::default();}
    let left = room - OVERHEAD;
    let layout = &plan.main;
    let planes = layout.expanded_pixels * 12;
    let full = input.len() as u64*4;
    let can_capture=allow_negative && layout.count<=256 && planes<=left
        && planes+OVERHEAD<=budget-plan.main_base;
    if !can_capture && full>left {return Ticket::default();}
    let mut digest = input_digest(input);
    if plan.pointwise {
        // A different budget may select the ordinary RGB path for the
        // same image. Do not share linear RGB, taps or optics across paths
        // even when the resulting tile dimensions happen to coincide.
        use sha2::{Digest,Sha256};
        let mut key=Sha256::new();
        key.update(b"pointwise-front-v1");
        key.update([u8::from(plan.film_log_peak.is_some())]);
        key.update(digest);
        digest=key.finalize().into();
    }
    let Some(key)=key(digest,width,height,params,layout,&plan.prepass,plan.halo,gpu.adapter_name())
        else {return Ticket::default()};
    let optics=Optics::key(pipe,digest,width,height,params,&plan.prepass,plan.halo,gpu.adapter_name())
        .filter(|k|k.bytes()<=plan.main_fields);
    let [negative_bytes,linear_bytes,optics_bytes]=replay_sizes(left,
        plan.original_negative.filter(|_|allow_negative),if can_capture {planes}else{0},
        full,optics.map_or(0,OpticsKey::bytes));
    let optics_key=optics.filter(|_|optics_bytes!=0);
    let mut ticket = Ticket {epoch,key,reserve:negative_bytes+linear_bytes+optics_bytes+OVERHEAD,
        negative_bytes,linear_bytes,optics_bytes,optics_key,prior:Surfaces::default(),workspace:None};
    // The old lease owns the entire entry throughout hashing and planning.
    // Revalidate before transfer. Drop any uncharged old planes before the
    // passive lease can be evicted, even when switching to a smaller grid.
    let Ok(mut cache)=engine.refined_cache.lock() else {return Ticket::default()};
    if cache.epoch!=epoch || cache.budget!=lease {return Ticket::default();}
    if let Some(entry)=cache.entry.take() {
        let mut old=entry.value;
        if entry.key==key {
            if entry.print_ev==params.print_exposure_ev.to_bits() && linear_bytes!=0 {
                ticket.prior.linear=old.linear.take()
                    .filter(|l| l.len()==input.len() && l.capacity() as u64*4<=linear_bytes);
            }
            ticket.prior.negative=old.negative.take()
                .filter(|n|gpu.can_replay_preview(n,layout.count,negative_bytes));
        }
        // The tile loop writes every core before either a display or cache
        // publication. Never recycle mismatched capacities, surface types or
        // partially written output. In particular this is NOT prior.linear.
        ticket.workspace=old.linear.take()
            .filter(|v|v.len()==input.len() && v.capacity()==input.len());
        // Reuse across a strength edit is checked separately by Optics::reuse.
        ticket.prior.optics=old.optics.take().filter(|o|o.bytes()<=optics_bytes);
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
    fn smaller_zoom_grid_never_evicts_a_previous_brightness_or_camera_hit() {
        // A previously unaffordable negative would crowd out linear RGB.
        assert_eq!(replay_sizes((104<<20)-OVERHEAD,None,70_342_464,39_419_904,4_384_000),
            [0,39_419_904,4_384_000]);
        assert_eq!(replay_sizes((64<<20)-OVERHEAD,Some(72_012_672),65_474_208,38_682_624,0),
            [0,38_682_624,0]);
        // A newly fitting linear plane must not crowd out camera scatter.
        assert_eq!(replay_sizes((64<<20)-OVERHEAD,Some(41_041_152),37_823_472,27_721_728,1_732_816),
            [37_823_472,0,1_732_816]);
        assert_eq!(replay_sizes(100,None,57,40,4),[0,40,4]);
        assert_eq!(replay_sizes(100,None,56,40,4),[56,40,4]);
        assert_eq!(replay_sizes(100,Some(80),70,40,4),[70,0,4]);
    }

    #[test]
    fn large_input_identity_covers_every_strip_and_is_worker_independent() {
        let mut input=vec![0.125f32; 3*512*1024+3];
        let original=input_digest(&input);
        assert_eq!(original,image_identity(bytemuck::cast_slice(&input),Bands::default()));
        let n=input.len()/3;
        for i in [0,n-1,n,n*2-1,n*2,n*3-1] {
            input[i]=f32::from_bits(0.125f32.to_bits()+1);
            assert_ne!(original,input_digest(&input));
            input[i]=0.125;
        }
    }

    #[test]
    fn negative_identity_is_conservative_except_print_and_display_exposure() {
        let p = params();
        let layout = plan::Layout::choose(crate::gpu_export::tile_plan(17,13,3,512,128<<20,0).unwrap(),17,13,3,true);
        let input = vec![0.125; 17*13*3];
        let id = |values:&[f32], settings:&MobileParams| key(input_digest(values),17,13,settings,&layout,&layout,3,"fixture").unwrap();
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
        assert_ne!(key(input_digest(&input),17,13,&p,&layout,&layout,4,"fixture").unwrap(),expected);
        assert_ne!(key(input_digest(&input),17,13,&p,&layout,&layout,3,"other").unwrap(),expected);
    }

    #[test]
    fn an_old_frame_cannot_publish_after_trim_regrant_or_cancel() {
        let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id = create(data.to_str().unwrap()).unwrap();
        let engine = get(id).unwrap();
        assert!(set_refined_cache_budget(id, MAX_CACHE_BYTES+1).is_err());
        let candidate = || Surfaces {linear:Some(vec![0.;12]),..Default::default()};
        let ticket = || Ticket {epoch:engine.refined_cache.lock().unwrap().epoch,
            reserve:OVERHEAD+48,linear_bytes:48,..Default::default()};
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
    fn bitmap_handoff_moves_checked_storage_only_after_successful_unlock() {
        let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id=create(data.to_str().unwrap()).unwrap();
        let engine=get(id).unwrap();
        set_refined_cache_budget(id,MAX_CACHE_BYTES).unwrap();
        let pending=||Some((Ticket {epoch:engine.refined_cache.lock().unwrap().epoch,
            reserve:OVERHEAD+24,linear_bytes:24,..Default::default()},Surfaces::default()));
        let mut pixels=vec![-0.,-0.25,3.5,0.2,0.3,1.];
        let ptr=pixels.as_ptr();
        let (bytes,_)=commit_bitmap(&engine,0,&params(),&mut pixels,pending(),|rgb|{
            assert!(engine.refined_cache.lock().unwrap().entry.is_none());
            assert_eq!(rgb.as_ptr(),ptr);
            assert_eq!(rgb[0].to_bits(),(-0f32).to_bits());
            Ok(())
        }).unwrap().unwrap();
        assert_eq!(bytes,OVERHEAD+24);
        assert!(pixels.is_empty());
        pixels=engine.refined_cache.lock().unwrap().entry.take().unwrap().value.linear.unwrap();
        assert_eq!(pixels.as_ptr(),ptr);
        let failure=commit_bitmap(&engine,0,&params(),&mut pixels,pending(),|_|Err(error("JNI_ERROR")));
        assert_eq!(failure.unwrap_err().code,"JNI_ERROR");
        assert!(engine.refined_cache.lock().unwrap().entry.is_none());
        let trim=commit_bitmap(&engine,0,&params(),&mut pixels,pending(),|_|{
            set_refined_cache_budget(id,0)?;
            set_refined_cache_budget(id,MAX_CACHE_BYTES)
        }).unwrap().unwrap();
        assert_eq!(trim.0,0);
        assert!(engine.refined_cache.lock().unwrap().entry.is_none());
        let cancelled=commit_bitmap(&engine,0,&params(),&mut vec![0.;6],pending(),|_|{cancel(id);Ok(())});
        assert_eq!(cancelled.unwrap_err().code,"CANCELLED");
        assert!(engine.refined_cache.lock().unwrap().entry.is_none());
        destroy(id);
    }

    #[test]
    #[cfg(not(feature="resource-audit"))]
    #[ignore="Explicit Vulkan bitmap handoff and X-TRA 400 replay"]
    fn actual_refined_bitmap_xtra_mist_matches_uncached_pixels() {
        assert_eq!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"));
        let data=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id=create(data.to_str().unwrap()).unwrap();
        let engine=get(id).unwrap();
        let lock=engine.render_lock.lock().unwrap();
        let (w,h)=(1152,1536);
        let external=u64::from(w)*u64::from(h)*16;
        let input:Vec<_>=(0..w*h*3).map(|i|match i%503 {
            17=>-0.4, 3=>3.2, 42=>-0., _=>0.001+((i*17+i/w)%691) as f32/675.
        }).collect();
        let mut p=params();
        p.film_stock="fujifilm_xtra_400".into();
        p.paper_stock="fujifilm_crystal_archive_typeii".into();
        p.diffusion_filter="black_pro_mist".into();
        p.print_exposure_ev=-0.12;
        p.metering="average".into();
        p.auto_exposure=true;
        p.preview_metering=Some(PreviewMetering {
            algorithm:PREVIEW_METERING_ALGORITHM.into(),source_revision:"fixture".into(),
            mapping_revision:"meter".into(),data_revision:"v1".into(),owner:"test".into(),
            method:p.metering.clone(),width:192,height:256,ev:2.12539,
        });
        set_refined_cache_budget(id,MAX_CACHE_BYTES).unwrap();
        let mut pointer=None;
        let mut captured=Vec::new();
        for (strength,mode) in [(0.04,"miss"),(1.94,"optics"),(1.94,"brightness")] {
            p.diffusion_strength=strength;
            let frame=render_for_bitmap(&engine,0,input.as_slice().into(),w,h,&p,external,|rgb|{
                // Same allocation from tile workspace to bitmap to passive lease.
                assert_eq!(*pointer.get_or_insert(rgb.as_ptr()),rgb.as_ptr());
                if mode=="brightness" {
                    assert!(bytemuck::cast_slice::<f32,u8>(rgb)==bytemuck::cast_slice::<f32,u8>(&captured));
                } else if mode=="optics" { captured.extend_from_slice(rgb); }
                Ok(())
            }).unwrap();
            let plan=frame.refined_plan.unwrap();
            assert_eq!(plan.cache_mode,mode);
            assert!(frame.pixels.is_empty() && frame.preview_cache.retained_bytes>0);
            assert!(frame.preview_cache.retained_bytes<=plan.cache_reserve_bytes);
            assert!(plan.estimated_peak_bytes<=512<<20);
            assert_eq!(frame.gpu.cpu_fallbacks,0);
            eprintln!("bitmap X-TRA {mode} batches={} finishUs={} peak={} ms={:.1}",
                frame.gpu.gpu_batches,plan.finish_us,plan.estimated_peak_bytes,frame.elapsed_ms);
        }
        set_refined_cache_budget(id,0).unwrap();
        let cold=render(&engine,0,&input,w,h,&p,external).unwrap();
        assert!(bytemuck::cast_slice::<f32,u8>(&cold.pixels)==bytemuck::cast_slice::<f32,u8>(&captured));
        assert!(linear_srgb_to_rgba8(&cold.pixels)==linear_srgb_to_rgba8(&captured));
        drop(lock);
        destroy(id);
    }

    #[test]
    #[ignore="Explicit Vulkan replay, run with FILMROOM_REQUIRE_GPU_SMOKE=1"]
    fn actual_refined_replay_matches_cold_with_camera_diffusion_and_hdr() {
        compare_replay_to_cold(1152,1536,&[false,true]);
    }

    #[test]
    #[ignore="Explicit Vulkan replay, run with FILMROOM_REQUIRE_GPU_SMOKE=1"]
    fn actual_zoom_2048_landscape_mist_replay_matches_cold() {
        // Exercise a row wider than ordinary preview and a different tile
        // grid, including the reduced Front path with no highlight boost.
        compare_replay_to_cold(2048,1536,&[true]);
    }

    fn compare_replay_to_cold(w:u32,h:u32,filters:&[bool]) {
        assert_eq!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"));
        let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id = create(data.to_str().unwrap()).unwrap();
        let engine = get(id).unwrap();
        let lock = engine.render_lock.lock().unwrap();
        let zoom=w.max(h)>MAX_EDGE;
        let input:Vec<_>=(0..w*h*3).map(|i|match i%503 {
            17=>-0.4, 3=>3.2, 42=>-0., _=>0.001+((i*17+i/w)%691) as f32/675.
        }).collect();
        let draw = |p:&MobileParams| {
            let frame=render(&engine,0,&input,w,h,p,u64::from(w)*u64::from(h)*16).unwrap();
            let plan=frame.refined_plan.unwrap();
            assert!(plan.estimated_peak_bytes<=u64::from(p.memory_budget_mi_b)<<20);
            assert!(frame.preview_cache.retained_bytes<=plan.cache_reserve_bytes);
            assert_eq!(frame.gpu.cpu_fallbacks,0);
            eprintln!("replay {w}x{h} mode={} batches={} keyUs={} elapsedMs={:.2} retained={} peak={}",
                plan.cache_mode,frame.gpu.gpu_batches,plan.key_us,frame.elapsed_ms,
                frame.preview_cache.retained_bytes,plan.estimated_peak_bytes);
            frame
        };
        let equal=|cached:&RenderOutput, reference:&RenderOutput| {
            assert_eq!(cached.pixels.len(),reference.pixels.len());
            let diff=cached.pixels.iter().zip(&reference.pixels)
                .position(|(x,y)|x.to_bits()!=y.to_bits());
            assert_eq!(diff,None);
            assert!(linear_srgb_to_rgba8(&cached.pixels)==linear_srgb_to_rgba8(&reference.pixels));
        };
        for &mist in filters {
            let mut p=params();
            if zoom {p.zoom_refinement_edge=Some(2048);}
            if mist {
                p.diffusion_filter="black_pro_mist".into();
                p.diffusion_strength=0.75;
                if !zoom {
                    p.output_gamut=false;
                    p.output_color_space="Display P3".into();
                    p.highlight_boost_ev=0.6;
                }
            } else { p.memory_budget_mi_b=508; }
            p.auto_exposure=true;
            p.preview_metering=Some(PreviewMetering {
                algorithm:PREVIEW_METERING_ALGORITHM.into(),source_revision:"fixture".into(),
                mapping_revision:"meter".into(),data_revision:"v1".into(),owner:"test".into(),
                method:p.metering.clone(),width:if w>h{256}else{192},height:if w>h{192}else{256},ev:0.45,
            });
            set_refined_cache_budget(id,MAX_CACHE_BYTES).unwrap();
            let base=draw(&p);
            assert_eq!(base.refined_plan.unwrap().cache_mode,"miss");
            let cold_batches=base.gpu.gpu_batches;
            p.print_exposure_ev=0.75;
            let print=draw(&p);
            let metrics=print.refined_plan.unwrap();
            assert_eq!(metrics.cache_mode,"negative");
            assert!(metrics.negative_bytes>0);
            assert_eq!([metrics.front_us,metrics.halation_us,metrics.film_density_us,
                metrics.dir_us,metrics.grain_us],[0;5]);
            if !mist && !zoom {
                // Direct mapping joins the cold chain down to one submit
                // per tile. Staging retains the intermediate fences. Print
                // replay must finish in a single submit per tile on both.
                let cold=base.refined_plan.unwrap();
                assert_eq!((metrics.core_width,metrics.core_height),(cold.core_width,cold.core_height));
                let tiles=u64::from(w.div_ceil(cold.core_width))*u64::from(h.div_ceil(cold.core_height));
                assert_eq!(tiles,2);
                assert_eq!(print.gpu.gpu_batches,tiles);
                if crate::mobile::full_chain_gpu().unwrap().mappable_primary_buffers() {
                    assert_eq!(cold_batches,tiles);
                } else {
                    assert!(print.gpu.gpu_batches<cold_batches);
                }
            } else {
                assert!(print.gpu.gpu_batches<cold_batches);
            }
            assert!(base.pixels != print.pixels);
            drop(base);
            p.brightness_ev=0.25;
            assert_eq!(draw(&p).refined_plan.unwrap().cache_mode,"brightness");
            p.brightness_ev= -0.9;
            let bright=draw(&p);
            assert_eq!(bright.refined_plan.unwrap().cache_mode,"brightness");
            assert_eq!(bright.gpu.gpu_batches,0);
            // Non-identity display transforms must not move transformed
            // values back into the pre-brightness linear cache.
            let bitmap=render_for_bitmap(&engine,0,input.clone().into(),w,h,&p,u64::from(w)*u64::from(h)*16,
                |rgb|{assert!(bytemuck::cast_slice::<f32,u8>(rgb)==bytemuck::cast_slice::<f32,u8>(&bright.pixels));Ok(())}).unwrap();
            assert_eq!(bitmap.gpu.gpu_batches,0);
            equal(&bitmap,&bright);
            drop(bitmap);
            // A brightness edit cannot evict the post-grain negative when
            // the multi-level lease fits. Only print and scan have to rerun.
            let before=p.clone();
            p.print_exposure_ev= -0.65;
            let after=draw(&p);
            assert_eq!(after.refined_plan.unwrap().cache_mode,"negative");
            let mixed=if mist {
                p.diffusion_strength=1.18;
                let changed=draw(&p);
                assert_eq!(changed.refined_plan.unwrap().cache_mode,"optics");
                assert!(changed.gpu.gpu_batches<cold_batches);
                assert!(changed.pixels!=after.pixels);
                Some(changed)
            }else{None};
            set_refined_cache_budget(id,0).unwrap();
            if let Some(ref mixed)=mixed {
                equal(mixed,&draw(&p));
                p.diffusion_strength=before.diffusion_strength;
            }
            equal(&after,&draw(&p));
            p=before;
            equal(&bright,&draw(&p));
            p.brightness_ev=0.;
            equal(&print,&draw(&p));
        }
        drop(lock);
        destroy(id);
    }
}
