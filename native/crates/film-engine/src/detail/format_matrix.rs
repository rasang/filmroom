//! Catalog and admission tests, without a GPU or photo allocation. Keep the
//! separate Vulkan comparison for actual numerical equivalence of field tiles.
use super::{DetailConfig, DetailContext, MIB, MobileParams, Rect, gpu, planned_gpu_field_bytes};
use crate::{gpu_export, mobile, profile_catalog, wide_preview};
use spektrafilm_core::{
    pipeline::{DiffusionScatteredFields, Pipeline},
    profile::load_profile_by_name,
};
use std::collections::HashMap;

const SOURCE: [u32; 2] = [6144, 8192];
// Width, height, execution MiB and external bytes per pixel. The Android
// original has a separate file and patch allowance. The two zoom inputs
// are float RGB or an RGBA bitmap, each with an RGBA destination. Smaller
// memory tiers may legitimately decline the larger frames at the probe.
const GRIDS: [[u32; 4]; 14] = [
    [6144, 8192, 512, 0], [8192, 6144, 512, 0],
    [1536, 2048, 512, 16], [2048, 1536, 512, 16], [2048, 2048, 512, 16],
    [1536, 2048, 512, 8], [2048, 1536, 512, 8], [2048, 2048, 512, 8],
    [2304, 3072, 768, 16], [3072, 2304, 768, 16], [3072, 3072, 1024, 16],
    [2304, 3072, 768, 8], [3072, 2304, 768, 8], [3072, 3072, 1024, 8],
];
const BINDING: u64 = 128 << 20;
const VIEW: Rect = Rect { x: 2039, y: 2981, w: 2048, h: 2200 };
const META: u64 = std::mem::size_of::<DiffusionScatteredFields>() as u64;

fn highlights(pipe:&Pipeline)->bool {
    let h=&pipe.params.film_render.halation;
    h.boost_ev!=0. || h.headroom_active()
}

fn config(params: MobileParams) -> DetailConfig {
    DetailConfig {
        original_grid: true, original_patch_only: true, region_output: true, gpu_attempt: true,
        width: SOURCE[0], height: SOURCE[1], initial_region: Some(VIEW), params,
        source_revision: "catalog".into(), mapping_revision: "oriented".into(), data_revision: "v1".into(),
        memory_budget_bytes: 551*MIB, disk_budget_bytes: 0, stage_cache_bytes: 32*MIB,
        spectrum_cache_bytes: 0,
    }
}

fn original(pipe: &Pipeline, c: &DetailConfig, halo: u32, suffix: u32, work: u64, fields: u64)
    -> Option<(usize,usize)> {
    let (w,h) = (c.width,c.height);
    let view = c.initial_region?;
    let budget = u32::try_from(DetailContext::preflight(c).ok()?.gpu_execution_budget_bytes/MIB).ok()?;
    let plan = |radius, bytes| gpu_export::original_tile_plan(w, h, radius, budget, BINDING, bytes).ok();
    let prepass = gpu::original_prepass(pipe,[w,h],budget,BINDING,work)?;
    let ordinary = plan(halo, fields);
    let staged = if gpu::prefer_split(halo,ordinary.as_ref()) {
        if crate::preview_experiment::v18() && pipe.gpu_diffusion_plans(w,h).1.is_some() {
            // The camera prepass above sees both fields. Only the split front
            // for print-linear taps receives a pipeline without the enlarger.
            let mut front=pipe.clone();
            front.params.enlarger.diffusion_filter.active=false;
            wide_preview::original_plan(&front,[w,h],budget,BINDING,fields)
        } else {
            wide_preview::original_plan(pipe,[w,h],budget,BINDING,fields)
        }
    } else { None };
    let radius = if staged.is_some() {suffix} else {halo};
    let tile = staged.or(ordinary)?;
    for t in [prepass, tile] {
        assert!(t.estimated_bytes <= u64::from(budget) << 20);
        assert!(u64::from(t.expanded_width)*u64::from(t.expanded_rows) <= gpu_export::ZOOM_DISPATCH_PIXELS);
    }
    let base = [tile.width.checked_sub(2)?.min(512) as usize, tile.rows.checked_sub(2)?.min(512) as usize];
    if base.contains(&0) { return None; }
    let full = [w as usize, h as usize];
    let [cw, ch] = gpu::original_shape(view, full, base, radius as usize)?;
    let pad = 2 * (radius as usize + 1);
    assert!((cw+pad)*(ch+pad) <= tile.expanded_width as usize * tile.expanded_rows as usize);
    let cells = ((view.x%cw+view.w).div_ceil(cw))*((view.y%ch+view.h).div_ceil(ch));
    assert!((1..=128).contains(&cells));
    Some(((w.div_ceil(prepass.width) * h.div_ceil(prepass.rows)) as usize, cells))
}

#[test]
fn every_stock_at_every_slider_position_and_reset_fits_original_and_hd() {
    // MainActivity.singleSlider uses Float arithmetic and max=200. Reset to
    // 35 mm is a separate value. The 135/120 print border is not optical pitch.
    let formats: Vec<f32> = (0..=200).map(|n| 8.0 + 112.0*n as f32/200.0)
        .chain([35.0]).collect();
    assert!(!formats[..201].contains(&35.0));
    let data = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let mut routes = 0;
    let mut stocks = 0;
    let mut attempts = [0; GRIDS.len()];
    let mut denied = [0; GRIDS.len()];
    let mut max_work = [(0,0); GRIDS.len()];
    let mut old_halo_limit = 0;
    let mut old_field_limit = 0;
    // Re-run all stock-specific calculations. Only memoize the integer tile
    // search for identical planner inputs, including the two phase supports,
    // camera grid, live bytes, route, physical PSF and tier.
    let mut plans = HashMap::new();
    for stock in profile_catalog::catalog().profiles {
        if !profile_catalog::FILMS.contains(&stock.id.as_str()) { continue; }
        stocks += 1;
        let film = load_profile_by_name(&data, &stock.id).unwrap();
        let paper = load_profile_by_name(&data, &stock.default_paper).unwrap();
        for route in ["print", "direct"] {
            if !profile_catalog::valid_route(&stock.id, &stock.default_paper, route) { continue; }
            routes += 1;
            for filter in ["off", "black_pro_mist"] {
                let mut c = config(MobileParams::default());
                c.params.film_stock=stock.id.clone();
                c.params.paper_stock=stock.default_paper.clone();
                c.params.output_route=route.into();
                c.params.diffusion_filter=filter.into();
                c.params.diffusion_strength=0.5;
                let params = c.params.preview_runtime_for_film(&film);
                let mut pipe = Pipeline::new(film.clone(), paper.clone(), params.clone()).with_params(params);
                for &mm in &formats {
                    c.params.film_format_mm = f64::from(mm);
                    pipe.params.camera.film_format_mm = mm;
                    // Orientation never changes optical pitch. Recompute the
                    // stock-dependent support once per long edge and all
                    // dimension-dependent plans for each exact orientation.
                    let mut support = (0,0,0,0);
                    for (i, [w,h,budget,bpp]) in GRIDS.into_iter().enumerate() {
                        let edge = w.max(h);
                        if support.0 != edge {
                            let pitch = mm*1000./edge as f32;
                            pipe.params.camera.pixel_size_um_override = Some(pitch);
                            let halo = pipe.gpu_preview_halo_pixels(pitch);
                            let (prefix, suffix) = pipe.gpu_preview_split_halos(pitch);
                            assert_eq!(halo, prefix+suffix-2);
                            // For stock defaults, DIR's physical core is enabled.
                            assert_eq!(halo, pipe.banded_halo_pixels(pitch));
                            support = (edge,halo,prefix,suffix);
                        }
                        let (_,halo,prefix,suffix) = support;
                        let camera = pipe.gpu_diffusion_plans(w, h).0.map(|p| p.d);
                        let work = pipe.gpu_preview_diffusion_working_bytes(w, h).unwrap() + META;
                        let fields = pipe.gpu_diffusion_retained_bytes(w, h).unwrap() + META;
                        let physical = pipe.params.film_render.halation.back_reflection.then_some(mm.to_bits());
                        let key = (i, prefix, suffix, camera, work, fields, physical, route,highlights(&pipe));
                        if edge == 8192 {
                            c.width = w;
                            c.height = h;
                            c.initial_region = Some(if w < h { VIEW } else {
                                Rect { x: VIEW.y, y: VIEW.x, w: VIEW.h, h: VIEW.w }
                            });
                            let plan = DetailContext::preflight(&c).unwrap_or_else(|e|
                                panic!("{} {route} {mm} {filter} {w}x{h}: {e:?}", stock.id));
                            assert_eq!(plan.gpu_execution_budget_bytes, 512*MIB);
                            assert_eq!(planned_gpu_field_bytes(&c).unwrap() as u64, work);
                            old_halo_limit += usize::from(halo >= 512);
                            let prior = pipe.gpu_diffusion_working_bytes(w, h).unwrap()+META;
                            old_field_limit += usize::from(prior >= 416<<20);
                        }
                        let result = *plans.entry(key).or_insert_with(|| {
                            if edge == 8192 { return original(&pipe, &c, halo, suffix, work, fields); }
                            let mut p = c.params.clone();
                            p.zoom_refinement_edge = Some(edge);
                            p.memory_budget_mi_b = budget;
                            p.zoom_staged_budget_abi = (edge == 3072).then_some(1);
                            p.validate().unwrap();
                            mobile::refined::matrix_plan(&pipe, w, h, halo, &p, BINDING,
                                u64::from(w)*u64::from(h)*u64::from(bpp))
                        });
                        attempts[i] += 1;
                        if let Some((pre, main)) = result {
                            assert!(pre>0 && main>0);
                            max_work[i] = (max_work[i].0.max(pre), max_work[i].1.max(main));
                        } else {
                            denied[i] += 1;
                            if denied[i] <= 6 {
                                eprintln!("rejected {} {route} {mm}mm {filter} {w}x{h} {bpp}B/px halo={halo} work={work} fields={fields}",stock.id);
                            }
                        }
                    }
                }
            }
        }
    }
    assert_eq!(stocks, profile_catalog::FILMS.len());
    assert_eq!(routes, 216);
    assert_eq!(attempts, [routes * formats.len() * 2; GRIDS.len()]);
    eprintln!("stock matrix: {stocks} films, {routes} routes, {} formats, 2 camera settings, {} distinct plans, old 1MP halo failures={old_halo_limit}, old global field failures={old_field_limit}, grids={GRIDS:?} attempts={attempts:?} rejected={denied:?} max(prepass,main)={max_work:?}", formats.len(), plans.len());
    assert!(old_halo_limit>0 && old_field_limit>0);
    assert_eq!(denied, [0; GRIDS.len()]);
    // A successful plan with hundreds of tiny jobs used to pass admission.
    // These are geometry limits, independent of GPU speed and cache hits.
    for ([w,h,_,bpp], (pre,main)) in GRIDS.into_iter().zip(max_work) {
        let (front_limit,main_limit) = if w.max(h)==8192 { (110,128) }
            else if w==h { (80,80) } else { (40,40) };
        assert!(pre<=front_limit && main<=main_limit,
            "excessive tile count on {w}x{h} {bpp}B/px: {pre} front, {main} main");
    }
}

/// Additional tiers are probes, including devices that cannot retain the
/// requested field. Keep the original fourteen mandatory grids independent.
/// The 1536 and 2048 rows precede the larger tiers so their results can be
/// counted as same-source, lower-resolution alternatives after a rejection.
#[test]
fn every_stock_extra_grids_and_lower_budget_fallbacks() {
    const EXTRA: [[u32; 4]; 32] = [
        [1152,1536,512,16], [1536,1152,512,16], [1536,1536,512,16],
        [1152,1536,512,8],  [1536,1152,512,8],  [1536,1536,512,8],
        [1152,1536,384,16], [1536,1152,384,16], [1536,1536,256,8],
        [1536,2048,384,16], [2048,1536,384,16], [2048,2048,256,8],
        [2304,3072,640,16], [3072,2304,640,16], [3072,3072,640,8],
        [4000,6000,512,0],  [6000,4000,512,0],  [8192,8192,512,0],
        [6143,8191,512,0],  [8191,6143,512,0],
        [6144,8192,336,0],  [8192,6144,128,0],
        [1536,1024,512,16], [1536,1025,512,16], [1536,1152,416,16],
        [1536,1536,448,16], [2048,1536,416,16], [2048,2048,448,16],
        [1536,1536,511,16], [2048,2048,511,16],
        [1536,1023,512,16], [1535,1535,512,16],
    ];
    let formats: Vec<f32> = (0..=200).map(|n|8.0 + 112.0*n as f32/200.0).chain([35.0]).collect();
    assert_eq!(formats.len(),202);
    let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let (mut films,mut routes)=(0usize,0usize);
    let mut attempts=[0usize;EXTRA.len()];
    let mut passed=attempts;
    let mut lower=attempts;
    let mut max_work=[(0usize,0usize);EXTRA.len()];
    let mut plans=HashMap::new();
    for stock in profile_catalog::catalog().profiles {
        if !profile_catalog::FILMS.contains(&stock.id.as_str()) { continue; }
        films+=1;
        let film=load_profile_by_name(&data,&stock.id).unwrap();
        let paper=load_profile_by_name(&data,&stock.default_paper).unwrap();
        for route in ["print","direct"] {
            if !profile_catalog::valid_route(&stock.id,&stock.default_paper,route) { continue; }
            routes+=1;
            for filter in ["off","black_pro_mist"] {
                let mut p=MobileParams::default();
                p.film_stock=stock.id.clone();
                p.paper_stock=stock.default_paper.clone();
                p.output_route=route.into();
                p.diffusion_filter=filter.into();
                p.diffusion_strength=0.5;
                let params=p.preview_runtime_for_film(&film);
                let mut pipe=Pipeline::new(film.clone(),paper.clone(),params.clone()).with_params(params);
                let mut c=config(p);
                for &mm in &formats {
                    c.params.film_format_mm=f64::from(mm);
                    pipe.params.camera.film_format_mm=mm;
                    let mut ok=[false;EXTRA.len()];
                    let mut support=(0,0,0,0);
                    for (i,[w,h,budget,bpp]) in EXTRA.into_iter().enumerate() {
                        attempts[i]+=1;
                        let edge=w.max(h);
                        if support.0!=edge {
                            let pitch=mm*1000./edge as f32;
                            pipe.params.camera.pixel_size_um_override=Some(pitch);
                            let halo=pipe.gpu_preview_halo_pixels(pitch);
                            let (prefix,suffix)=pipe.gpu_preview_split_halos(pitch);
                            assert_eq!(halo,prefix+suffix-2);
                            support=(edge,halo,prefix,suffix);
                        }
                        let (_,halo,prefix,suffix)=support;
                        let d=pipe.gpu_diffusion_plans(w,h).0.map(|p|p.d);
                        let work=pipe.gpu_preview_diffusion_working_bytes(w,h).unwrap()+META;
                        let fields=pipe.gpu_diffusion_retained_bytes(w,h).unwrap()+META;
                        let physical=pipe.params.film_render.halation.back_reflection.then_some(mm.to_bits());
                        // Only the integer search is memoized, and only when
                        // both phase supports and all admitted charges match.
                        let key=(i,prefix,suffix,d,work,fields,physical,route,highlights(&pipe));
                        let result=*plans.entry(key).or_insert_with(|| {
                            if bpp==0 {
                                c.width=w;
                                c.height=h;
                                c.memory_budget_bytes=(budget as usize+39)*MIB;
                                let (vw,vh)=if w>h {(2200,2048)} else {(2048,2200)};
                                let (x,y)=if w%2!=0 {
                                    // True right/bottom boundary, including odd last boxes.
                                    (w as usize-vw,h as usize-vh)
                                } else {((w as usize-vw)/2,(h as usize-vh)/2)};
                                c.initial_region=Some(Rect{x,y,w:vw,h:vh});
                                assert_eq!(planned_gpu_field_bytes(&c).unwrap() as u64,work);
                                match DetailContext::preflight(&c) {
                                    Ok(plan)=>{
                                        assert!(plan.peak_reserved_bytes<=c.memory_budget_bytes);
                                        assert_eq!(plan.gpu_execution_budget_bytes,budget as usize*MIB);
                                    }
                                    Err(super::DetailError::Unsupported(reason)) if reason=="gpu_detail_memory_budget"=>return None,
                                    Err(e)=>panic!("unexpected admission failure {route} {mm} {filter} {w}x{h}: {e:?}"),
                                }
                                return original(&pipe,&c,halo,suffix,work,fields);
                            }
                            let mut p=c.params.clone();
                            p.zoom_refinement_edge=(edge>1536).then_some(edge);
                            p.memory_budget_mi_b=budget;
                            p.zoom_staged_budget_abi=(edge==3072).then_some(1);
                            p.validate().unwrap();
                            let probe=||mobile::refined::matrix_plan(&pipe,w,h,halo,&p,BINDING,
                                u64::from(w)*u64::from(h)*u64::from(bpp));
                            let candidate=probe();
                            if edge<=2048 && budget<512 {
                                assert!(candidate.is_none_or(|(a,b)|a.max(b)<=256));
                            }
                            if edge<=1536 && candidate.is_none() {
                                // Preserve every legacy admission except the explicitly
                                // rejected low-budget grids with >256 jobs per stage.
                                let old=crate::preview_experiment::with_mask(0,probe);
                                assert!(old.is_none_or(|(a,b)|budget<512 && a.max(b)>256),
                                    "lost {w}x{h} {budget} MiB {mm} {filter} old={old:?}");
                            }
                            candidate
                        });
                        if let Some((front,main))=result {
                            assert!(front>0 && main>0);
                            if bpp==0 {assert!(main<=128);}
                            max_work[i]=(max_work[i].0.max(front),max_work[i].1.max(main));
                            passed[i]+=1;
                            ok[i]=true;
                        } else if let Some(j)=match i {
                            9..=11=>Some(i-3), 12=>Some(0), 13=>Some(1), 14=>Some(5), _=>None,
                        } {
                            let [tw,th,tier,bytes]=EXTRA[j];
                            assert!(j<i && tier<=budget && bytes==bpp && tw*h==th*w);
                            lower[i]+=usize::from(ok[j]);
                        }
                    }
                }
            }
        }
    }
    assert_eq!(films,profile_catalog::FILMS.len());
    assert_eq!(routes,216);
    assert_eq!(attempts,[216*202*2;EXTRA.len()]);
    for (i,[w,h,budget,bpp]) in EXTRA.into_iter().enumerate() {
        let denied=attempts[i]-passed[i];
        assert!(lower[i]<=denied);
        eprintln!("EXTRA_GRID {w}x{h} budget_mib={budget} bpp={bpp} attempts={} passed={} denied={denied} lower_1536_if_denied={} max_tiles(front,main)={:?}",
            attempts[i],passed[i],lower[i],max_work[i]);
    }
    assert_eq!(passed[..6],attempts[..6]);
    assert_eq!(passed[22..24],attempts[22..24]);
    assert_eq!(passed[30..32],attempts[30..32]);
    assert!(passed[15..20].iter().all(|n|*n>0));
    assert!(passed.iter().zip(attempts).any(|(&ok,n)|ok<n));
    eprintln!("EXTRA_MATRIX films={films} routes={routes} formats={} filters=2 grids={} attempts={} passed={} denied={} distinct_plans={}",
        formats.len(),EXTRA.len(),attempts.iter().sum::<usize>(),passed.iter().sum::<usize>(),
        attempts.iter().sum::<usize>()-passed.iter().sum::<usize>(),plans.len());
}

#[test]
fn android_original_budget_includes_the_patch_gutter_and_preserves_dynamic_caps() {
    let mut c=config(MobileParams::default());
    assert_eq!(super::gpu_output_bytes(&c),514*514*24+128*1024);
    for (total,execution) in [(375,336),(512,473),(550,511),(551,512)] {
        c.memory_budget_bytes=total*MIB;
        let plan=DetailContext::preflight(&c).unwrap();
        assert_eq!(plan.gpu_execution_budget_bytes,execution*MIB);
        assert!(plan.peak_reserved_bytes<=total*MIB);
    }
    c.initial_region=Some(Rect{x:0,y:0,w:4096,h:1024});
    assert!(matches!(DetailContext::preflight(&c),Err(super::DetailError::InvalidGeometry(_))));
}

#[test]
fn cinestill_black_mist_split_also_covers_offset_viewports_and_lower_budgets() {
    let mut c=config(MobileParams::default());
    c.params.film_stock="cinestill_800t".into();
    c.params.paper_stock="kodak_2383".into();
    c.params.diffusion_filter="black_pro_mist".into();
    // Slider stop 184. The global field retains about 108 MiB, leaving
    // less than the nominal 1 MP for the combined halo of this stock.
    let mm=8.0_f32+112.0*184./200.;
    c.params.film_format_mm=f64::from(mm);
    let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let film=load_profile_by_name(&data,&c.params.film_stock).unwrap();
    let sheet=load_profile_by_name(&data,&c.params.paper_stock).unwrap();
    let mut p=c.params.preview_runtime_for_film(&film);
    let pitch=mm*1000./8192.;
    p.camera.pixel_size_um_override=Some(pitch);
    let pipe=Pipeline::new(film,sheet,p.clone()).with_params(p).with_export_optics();
    let halo=pipe.gpu_preview_halo_pixels(pitch);
    let suffix=pipe.gpu_preview_split_halos(pitch).1;
    let work=pipe.gpu_preview_diffusion_working_bytes(c.width,c.height).unwrap()+META;
    let fields=pipe.gpu_diffusion_retained_bytes(c.width,c.height).unwrap()+META;
    assert_eq!(halo,390);
    assert!(fields>=108<<20);
    for (budget,view) in [(512,Rect{x:2005,y:1824,w:2236,h:2106}),(500,VIEW)] {
        c.memory_budget_bytes=(budget as usize+39)*MIB;
        c.initial_region=Some(view);
        let reserve=DetailContext::preflight(&c).unwrap();
        assert_eq!(reserve.gpu_execution_budget_bytes,budget as usize*MIB);
        let ordinary=gpu_export::original_tile_plan(c.width,c.height,halo,budget,BINDING,fields).unwrap();
        let base=[ordinary.width as usize-2,ordinary.rows as usize-2];
        // The old threshold only looked at halo >= 395 and lost both
        // viewports, despite the individual GPU rectangles being legal.
        assert!(gpu::original_shape(view,[6144,8192],base,halo as usize).is_none());
        assert!(gpu::prefer_split(halo,Some(&ordinary)));
        let (_,cells)=original(&pipe,&c,halo,suffix,work,fields).unwrap();
        assert!(cells<=36);
    }
    // At the minimum execution budget even the staged pass cannot keep
    // this field. Reject it without truncating the halo or overspending.
    assert!(wide_preview::original_plan(&pipe,SOURCE,336,BINDING,fields).is_none());
}

#[test]
fn omitted_paper_and_film_use_the_real_scan_route_and_guard_donor_grain() {
    let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    // Removing paper can retain the prior "print" preference. With no
    // film, residual grain requires the whole-photo route. A saved direct
    // preference alone cannot authorize a nonexistent film on the ROI path.
    for (stock,paper,route,grain,scan,roi) in [
        ("kodak_portra_400","none","print",1.,true,true),
        ("cinestill_800t","none","direct",1.,true,true),
        ("kodak_trix","none","direct",1.,true,true),
        ("none","kodak_portra_endura","print",1.,false,false),
        ("none","kodak_portra_endura","print",0.,false,true),
        ("none","kodak_portra_endura","direct",0.,false,false),
        ("none","none","print",0.,true,true),
    ] {
        let mut p=MobileParams::default();
        p.film_stock=stock.into();
        p.paper_stock=paper.into();
        p.output_route=route.into();
        p.grain_amount=grain;
        p.film_format_mm=if stock=="none" {35.} else {8.};
        p.validate().unwrap();
        let c=config(p.clone());
        let decision=DetailContext::preflight(&c);
        if roi {
            assert_eq!(decision.unwrap().gpu_execution_budget_bytes,512*MIB);
        } else {
            assert!(matches!(decision,Err(super::DetailError::Unsupported(_))));
        }
        let film=load_profile_by_name(&data,stock).unwrap();
        let params=p.preview_runtime_for_film(&film);
        let sheet=load_profile_by_name(&data,paper).unwrap();
        let mut pipe=Pipeline::new_with_spectral(film,sheet,params,&data).unwrap();
        assert_eq!(pipe.params.io.scan_film,scan);
        assert_eq!(pipe.donor_grain.is_some(),stock=="none" && grain>0.);
        for [w,h,budget,bpp] in [[6144,8192,512,0],[1536,2048,512,16],[2304,3072,768,8]] {
            let edge=w.max(h);
            let pitch=p.film_format_mm as f32*1000./edge as f32;
            pipe.params.camera.pixel_size_um_override=Some(pitch);
            let halo=pipe.gpu_preview_halo_pixels(pitch);
            if edge==8192 {
                if !roi { continue; }
                let (_,suffix)=pipe.gpu_preview_split_halos(pitch);
                let work=pipe.gpu_preview_diffusion_working_bytes(w,h).unwrap()+META;
                let fields=pipe.gpu_diffusion_retained_bytes(w,h).unwrap()+META;
                assert_eq!(planned_gpu_field_bytes(&c).unwrap() as u64,work);
                assert!(original(&pipe,&c,halo,suffix,work,fields).is_some(),"{stock}/{paper}");
            } else {
                let mut zoom=p.clone();
                zoom.zoom_refinement_edge=Some(edge);
                zoom.memory_budget_mi_b=budget;
                zoom.zoom_staged_budget_abi=(edge==3072).then_some(1);
                zoom.validate().unwrap();
                let external=u64::from(w)*u64::from(h)*u64::from(bpp);
                assert!(mobile::refined::matrix_plan(&pipe,w,h,halo,&zoom,BINDING,external).is_some(),
                    "{stock}/{paper} {edge}");
            }
        }
    }
}

#[test]
#[ignore = "requires serialized real Vulkan execution window"]
fn real_gpu_original_large_camera_field_matches_whole_export_at_every_seam() {
    use spektrafilm_math::{image::ImageBuf, precision::from_f64};
    use spektrafilm_model::diffusion::{blur_scattered_field_controlled, preview_camera};
    let backend = mobile::full_chain_gpu().expect("Vulkan backend");
    for (w,h,edge,refined) in [(1539,1025,2048,false),(1536,1152,1536,true),(1536,1536,1536,true)] {
        let small = ImageBuf::from_data(w, h,
            (0..w*h*3).map(|i| from_f64((i % 157) as f64 / 73. - 0.2)).collect());
        let plan = spektrafilm_gpu::DiffusionGpuPlan {
            small_w:w, small_h:h, d:1, p_s:0.3,
            sigmas:vec![0.51, 4.215, 18.], coeffs:vec![[0.1,0.3,0.2],[0.7,0.3,0.5],[0.2,0.4,0.3]],
        };
        let grid=preview_camera::Grid::new(edge,refined);
        assert!(grid.tiled(u64::from(w)*u64::from(h)));
        let expected = blur_scattered_field_controlled(backend, &small, &plan, || true).unwrap();
        let actual = grid.blur(backend, &small, &plan, || true, || {}).unwrap();
        assert_eq!(actual.len(), expected.len());
        assert!(actual.iter().zip(&expected).all(|(a, b)| a.to_bits()==b.to_bits()));
        eprintln!("CAMERA_SEAM {w}x{h} edge={edge} bit_equal={}",actual.len());
    }
}

/// Small, odd-sized spectral fixture. Pin the physical *sampling pitch* to
/// that of the 50 MP original, independent of the fixture's pixel count.
/// This is a numerical test, never a proxy for time to draw a full viewport.
#[test]
#[ignore="serialized Vulkan: stock-by-stock preview and export color comparison"]
fn real_gpu_catalog_original_matches_export_at_three_physical_pitches() {
    use spektrafilm_core::{pipeline::TileContext,output_color::to_linear_srgb};
    use spektrafilm_gpu::{CheckedPreviewFields, PreviewOutput};
    let gpu=mobile::full_chain_gpu().expect("Vulkan required");
    let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let (w,h)=(67u32,45u32);
    let input:Vec<f32>=(0..w*h*3).map(|i|if i%203==0 {2.85} else {
        let x=i/3%w;
        let y=i/3/w;
        (0.003+((x*7+y*19+i%3*31)%137) as f32/142.).powi(2)
    }).collect();
    let read=|x:u32,y:u32,tw:u32,th:u32| {
        let mut v=Vec::with_capacity((tw*th*3) as usize);
        for j in y..y+th {
            let i=((j*w+x)*3) as usize;
            v.extend_from_slice(&input[i..i+(tw*3) as usize]);
        }
        Some(v)
    };
    let mut count=0;
    let mut comparisons=0;
    let mut worst_peak=0f64;
    let mut worst_mean=0f64;
    let mut worst_srgb8=0u8;
    let mut different_codes=0usize;
    let mut different_linear=0usize;
    let mut checked_codes=0usize;
    let mut failures=0;
    for stock in profile_catalog::catalog().profiles {
        if !profile_catalog::FILMS.contains(&stock.id.as_str()) {continue;}
        let film=load_profile_by_name(&data,&stock.id).unwrap();
        let paper=load_profile_by_name(&data,&stock.default_paper).unwrap();
        for route in ["print","direct"] {
            if !profile_catalog::valid_route(&stock.id,&stock.default_paper,route) {continue;}
            let mut p=MobileParams::default();
            p.film_stock=stock.id.clone();
            p.paper_stock=stock.default_paper.clone();
            p.output_route=route.into();
            p.diffusion_filter="black_pro_mist".into();
            p.diffusion_strength=0.5;
            p.validate().unwrap();
            let mut pipe=Pipeline::new_with_spectral(film.clone(),paper.clone(),
                p.preview_runtime_for_film(&film),&data).unwrap().with_export_optics();
            for mm in [8f32,35.,120.] {
                pipe.params.camera.film_format_mm=mm;
                pipe.params.camera.pixel_size_um_override=Some(mm*1000./8192.);
                let label=||format!("{} {route} {mm}mm",stock.id);
                // Separate construction and readbacks. A preview reduction
                // error must not be copied into the export reference.
                let export_fields=pipe.diffusion_scattered_fields_gpu_tiled_controlled(
                    w,h,w,h,read,||true,gpu).unwrap_or_else(||panic!("export fields {}",label()));
                let reference=pipe.process_gpu_resident_tile_f32_controlled(&input,w,h,
                    TileContext{full_width:w,full_height:h,x:0,y:0},gpu,Some(&export_fields),||true)
                    .unwrap_or_else(||panic!("export {}",label()));
                let display=|rgb|to_linear_srgb(rgb,&pipe.params.io.output_color_space);
                let reference_rgb:Vec<_>=reference.data.chunks_exact(3).map(|a|
                    display([a[0] as f64,a[1] as f64,a[2] as f64])).collect();
                let reference_display:Vec<f32>=reference_rgb.iter().flatten().map(|&v|v as f32).collect();
                let reference_bytes=mobile::linear_srgb_to_rgba8(&reference_display);
                assert_eq!(reference_bytes.len(),(w*h*4) as usize);
                let fields=pipe.diffusion_scattered_fields_gpu_preview_bounded(
                    [w,h],[w,h],u64::from(w*h),read,||true,gpu)
                    .unwrap_or_else(||panic!("preview fields {}",label()));
                assert_eq!(fields.highlight_max_raw,export_fields.highlight_max_raw,"{}",label());
                let fields=CheckedPreviewFields::new(fields,|f|f.camera.as_ref()
                    .filter(|cam|cam.disk.is_none()).map(|cam|&cam.field)).unwrap();
                let log=wide_preview::film_log(&pipe,gpu,&fields,[w,h],&input,&mut ||true)
                    .unwrap_or_else(||panic!("prefix {}",label()));
                for split in [false,true] {
                    let pixels=if split {&log} else {&input};
                    let mut out=vec![f32::NAN;input.len()];
                    let r=[0,0,w,h];
                    let mut tile=PreviewOutput::for_original_proof(pixels,[w,h],r,r,&mut out).unwrap();
                    let before=gpu.thread_submits();
                    let scope=gpu.original_tile_scope(1,(w*h) as usize,None);
                    if split {
                        pipe.process_gpu_preview_from_log_into(&mut tile,gpu,None,||true)
                            .unwrap_or_else(||panic!("suffix {}",label()));
                    } else {
                        if let Some(field)=fields.camera_field() {tile.set_camera_field(field);}
                        pipe.process_gpu_preview_into(&mut tile,gpu,Some(&fields),||true)
                            .unwrap_or_else(||panic!("ordinary {}",label()));
                    }
                    drop(scope);
                    assert!(gpu.thread_submits()>before,"{} split={split}",label());
                    assert_eq!(reference.data.len(),out.len());
                    // Export rounds to RGB32F on disk. Include signed zero.
                    let changed = reference.data.iter().zip(&out)
                        .filter(|(a,b)| (**a as f32).to_bits() != b.to_bits()).count();
                    different_linear += changed;
                    let mut peak=0f64;
                    let mut sum=0f64;
                    let mut preview_display=Vec::with_capacity(out.len());
                    for (&old,b) in reference_rgb.iter().zip(out.chunks_exact(3)) {
                        let new=display([b[0] as f64,b[1] as f64,b[2] as f64]);
                        preview_display.extend(new.map(|v|v as f32));
                        for (u,v) in old.into_iter().zip(new) {
                            let error=(u-v).abs();
                            assert!(error.is_finite(),"{} split={split}",label());
                            peak=peak.max(error);
                            sum+=error;
                        }
                    }
                    let mean=sum/out.len() as f64;
                    // The Android display writes opaque RGBA using this
                    // encoder. Count RGB channels only; alpha must be exact.
                    let preview_bytes=mobile::linear_srgb_to_rgba8(&preview_display);
                    assert_eq!(preview_bytes.len(),reference_bytes.len());
                    let mut code_peak=0u8;
                    for (a,b) in reference_bytes.chunks_exact(4).zip(preview_bytes.chunks_exact(4)) {
                        assert_eq!((a[3],b[3]),(255,255));
                        for c in 0..3 {
                            let delta=a[c].abs_diff(b[c]);
                            code_peak=code_peak.max(delta);
                            different_codes+=usize::from(delta!=0);
                            checked_codes+=1;
                        }
                    }
                    if changed!=0 || peak>=0.002 || mean>=0.00002 || code_peak!=0 {
                        failures+=1;
                        eprintln!("mismatch {} split={split} linear_changed={changed} peak={peak} mean={mean} srgb8={code_peak}",label());
                    }
                    worst_peak=worst_peak.max(peak);
                    worst_mean=worst_mean.max(mean);
                    worst_srgb8=worst_srgb8.max(code_peak);
                    comparisons+=1;
                }
                count+=1;
            }
        }
    }
    eprintln!("CATALOG_RGB {count} cases comparisons={comparisons} failures={failures} peak={worst_peak} worst_mean={worst_mean} srgb8_peak={worst_srgb8} srgb8_changed={different_codes}/{checked_codes} linear_changed={different_linear}/{checked_codes}");
    assert!(gpu.is_healthy());
    assert_eq!(count,216*3);
    assert_eq!(comparisons,count*2);
    assert_eq!(checked_codes,input.len()*comparisons);
    assert_eq!(different_linear,0);
    assert_eq!(different_codes,0);
    assert_eq!(worst_srgb8,0);
    assert_eq!(failures,0);
}

#[test]
fn serial_print_budget_covers_tap_and_render_without_full_gpu_uploads() {
    use super::{serial_print_bytes,print_grid};
    let (peak,main)=serial_print_bytes(SOURCE,Some(3),3).unwrap();
    let (n,window)=print_grid(SOURCE,3).unwrap();
    assert_eq!(n,2048*2731);
    assert!(main>=36*n+36*window && main>=24*n+48*window);
    assert!(peak>=48*n+108*1048576 && peak+96*1048576<512*1048576);
    assert!(serial_print_bytes([30001,1],Some(1),3).is_none());
    assert!(serial_print_bytes(SOURCE,None,0).is_none());
    for [w,h] in [SOURCE,[30000,31],[33,29999],[1001,2003],[2049,1311]] {
        for d in [1,2,3,4,7,32,48,177,512] {
            let (_,limit)=print_grid([w,h],d).unwrap();
            for tw in (1..=w).step_by(31).chain([w]) {
                let th=h.min((spektrafilm_gpu::ORIGINAL_PATCH_PIXELS/tw as u64) as u32);
                for (x,y) in [(0,0),(w-tw,h-th),((w-tw)/2,(h-th)/2)] {
                    let [_,_,cw,ch]=spektrafilm_gpu::DiffusionScatteredGpu::required_crop(
                        w.div_ceil(d),h.div_ceil(d),d,x,y,tw,th).unwrap();
                    assert!(u64::from(cw)*u64::from(ch)<=limit);
                }
            }
        }
    }
}

// Real stock, paper, pitch and filter models. Only the integer planner
// results for identical inputs are reused. This is admission, not timing.
#[test]
fn every_original_camera_and_print_filter_pair_at_every_film_pitch() {
    let filters=["off","black_pro_mist","glimmerglass","pro_mist","cinebloom"];
    let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let [w,h]=SOURCE;
    let mut plans=HashMap::new();
    let mut totals=[0usize;5];
    let mut denied=[0usize;5];
    let mut lost=0;
    let mut old_denied=0;
    let mut worst=(0,0);
    for stock in profile_catalog::catalog().profiles {
        if !profile_catalog::FILMS.contains(&stock.id.as_str()) {continue;}
        let film=load_profile_by_name(&data,&stock.id).unwrap();
        let paper=load_profile_by_name(&data,&stock.default_paper).unwrap();
        for route in ["direct","print"] {
            if !profile_catalog::valid_route(&stock.id,&stock.default_paper,route) {continue;}
            let mut c=config(MobileParams::default());
            c.params.film_stock=stock.id.clone();
            c.params.paper_stock=stock.default_paper.clone();
            c.params.output_route=route.into();
            c.params.diffusion_strength=0.5;
            c.params.print_diffusion_strength=0.5;
            let params=c.params.preview_runtime_for_film(&film);
            let mut pipe=Pipeline::new(film.clone(),paper.clone(),params.clone()).with_params(params);
            for camera in filters {
                c.params.diffusion_filter=camera.into();
                for (pi,print) in filters.into_iter().enumerate() {
                    if route=="direct" && pi>0 {continue;}
                    c.params.print_diffusion_filter=print.into();
                    let p=c.params.preview_runtime_for_film(&film);
                    pipe.params.camera.diffusion_filter=p.camera.diffusion_filter;
                    pipe.params.enlarger.diffusion_filter=p.enlarger.diffusion_filter;
                    for mm in (0..=200).map(|n|8.+112.*n as f32/200.).chain([35.]) {
                        let pitch=mm*1000./8192.;
                        c.params.film_format_mm=f64::from(mm);
                        pipe.params.camera.film_format_mm=mm;
                        pipe.params.camera.pixel_size_um_override=Some(pitch);
                        let (prefix,suffix)=pipe.gpu_preview_split_halos(pitch);
                        let halo=pipe.gpu_preview_halo_pixels(pitch);
                        let (cam,enl)=pipe.gpu_diffusion_plans(w,h);
                        assert_eq!(enl.is_some(),pi>0);
                        let pixels=|f:&spektrafilm_gpu::DiffusionGpuPlan|u64::from(f.small_w)*u64::from(f.small_h);
                        let a=cam.as_ref().map_or(0,pixels);
                        let b=enl.as_ref().map_or(0,pixels);
                        let psf=pipe.gpu_halation_working_bytes(w,h).unwrap();
                        let original_fields=pipe.gpu_diffusion_retained_bytes(w,h).unwrap()+META;
                        let old=if pi>0 {(a+b)*192+psf+META}
                            else {pipe.gpu_preview_diffusion_working_bytes(w,h).unwrap()+META};
                        let (work,fields)=if let Some(plan)=enl.as_ref() {
                            let (peak,main)=super::serial_print_bytes(SOURCE,cam.as_ref().map(|p|p.d),plan.d).unwrap();
                            (peak+psf+META,main+psf+META)
                        } else {(old,original_fields)};
                        assert!(fields<=work && work<=old);
                        let physical=pipe.params.film_render.halation.back_reflection.then_some(mm.to_bits());
                        let key=(prefix,suffix,a,b,physical,work,old,fields,route,highlights(&pipe),cam.as_ref().map(|p|p.d));
                        let (prior,current)=*plans.entry(key).or_insert_with(|| {
                            assert_eq!(planned_gpu_field_bytes(&c).unwrap() as u64,work);
                            let prior=crate::preview_experiment::with_mask(31,||{
                                assert_eq!(planned_gpu_field_bytes(&c).unwrap() as u64,old);
                                original(&pipe,&c,halo,suffix,old,original_fields)
                            });
                            let current=original(&pipe,&c,halo,suffix,work,fields);
                            (prior,current)
                        });
                        totals[pi]+=1;
                        if prior.is_none() && pi>0 {old_denied+=1;}
                        if let Some((pre,cells))=current {
                            worst=(worst.0.max(pre),worst.1.max(cells));
                        } else {
                            if denied[pi]==0 {eprintln!("PRINT_REJECT {} {mm} {camera} {print} {halo} {fields} {work}",stock.id);}
                            denied[pi]+=1;
                            lost+=usize::from(prior.is_some());
                        }
                    }
                }
            }
        }
    }
    eprintln!("PRINT_MATRIX totals={totals:?} prior_print_denied={old_denied} now_denied={denied:?} lost={lost} max_front_cells={worst:?} unique={}",plans.len());
    assert_eq!(totals,[218160,93930,93930,93930,93930]);
    assert_eq!(lost,0);
    assert_eq!(denied,[0;5]);
    assert!(old_denied>0);
}

#[test]
fn original_front_releases_its_rgb_tiles_before_large_dual_blurs() {
    let mut c=config(MobileParams::default());
    c.params.film_stock="kodak_portra_400".into();
    c.params.paper_stock="kodak_portra_endura".into();
    c.params.output_route="print".into();
    c.params.film_format_mm=120.;
    c.params.diffusion_filter="glimmerglass".into();
    c.params.print_diffusion_filter="glimmerglass".into();
    c.params.diffusion_strength=0.5;
    c.params.print_diffusion_strength=0.5;
    let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let film=load_profile_by_name(&data,&c.params.film_stock).unwrap();
    let paper=load_profile_by_name(&data,&c.params.paper_stock).unwrap();
    let mut p=c.params.preview_runtime_for_film(&film);
    p.camera.pixel_size_um_override=Some(120000./8192.);
    let pipe=Pipeline::new(film,paper,p.clone()).with_params(p).with_export_optics();
    let [w,h]=SOURCE;
    let (a,b)=pipe.gpu_diffusion_plans(w,h);
    assert_eq!((a.unwrap().d,b.unwrap().d),(3,3));
    let work=planned_gpu_field_bytes(&c).unwrap() as u64;
    let prior=gpu_export::original_tile_plan(w,h,0,512,BINDING,work).unwrap();
    let plan=gpu::original_prepass(&pipe,SOURCE,512,BINDING,work).unwrap();
    let count=|t:gpu_export::TilePlan|w.div_ceil(t.width)*h.div_ceil(t.rows);
    assert!(count(plan)<count(prior) && count(plan)<=64);
    assert!(plan.estimated_bytes>=work+(96<<20) && plan.estimated_bytes<=512<<20);
    assert!(gpu::original_prepass(&pipe,SOURCE,450,BINDING,work).is_none());
    assert!(gpu::original_prepass(&pipe,SOURCE,512,BINDING,0).is_none());
    assert!(gpu::original_prepass(&pipe,SOURCE,512,BINDING,u64::MAX).is_none());
    eprintln!("DUAL_PREPASS old_tiles={} new_tiles={} peak={}",count(prior),count(plan),plan.estimated_bytes);
}

#[test]
fn original_camera_keeps_responsive_strips_without_starving_narrow_budgets() {
    let mut c=config(MobileParams::default());
    c.params.film_stock="kodak_portra_400".into();
    c.params.paper_stock="kodak_2383".into();
    c.params.output_route="direct".into();
    c.params.film_format_mm=120.;
    c.params.diffusion_filter="black_pro_mist".into();
    c.params.diffusion_strength=0.5;
    let data=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let film=load_profile_by_name(&data,&c.params.film_stock).unwrap();
    let paper=load_profile_by_name(&data,&c.params.paper_stock).unwrap();
    let mut p=c.params.preview_runtime_for_film(&film);
    p.camera.pixel_size_um_override=Some(120000./8192.);
    let pipe=Pipeline::new(film,paper,p.clone()).with_params(p).with_export_optics();
    for [w,h] in [SOURCE,[8192,6144]] {
        let (cam,enl)=pipe.gpu_diffusion_plans(w,h);
        assert_eq!(cam.unwrap().d,4);
        assert!(!highlights(&pipe) && enl.is_none());
        let work=pipe.gpu_preview_diffusion_working_bytes(w,h).unwrap()+META;
        for budget in [448,512] {
            let old=crate::gpu_export::original_tile_plan(w,h,0,budget,BINDING,work).unwrap();
            let current=gpu::original_prepass(&pipe,[w,h],budget,BINDING,work).unwrap();
            assert_eq!((old.width,current.width),(w,w));
            assert!(current.estimated_bytes <= u64::from(budget)<<20);
            if budget==512 {
                assert_eq!(current.rows,old.rows);
            } else {
                assert!(current.rows>old.rows);
            }
        }
    }
}
