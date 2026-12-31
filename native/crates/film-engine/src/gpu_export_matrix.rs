//! These are production planning checks. They do not allocate the 50 MP
//! image or substitute for an independently rendered image comparison.
use super::*;
use crate::{
    mobile::MobileParams,
    profile_catalog::{self, FILMS, PAPERS},
};
use spektrafilm_core::profile::load_profile_by_name;
use std::collections::HashMap;

#[test]
fn clipped_cost_matches_each_cut_including_thin_last_tiles() {
    for n in 1..=91u32 {
        for c in 1..=n {
            for r in [0, 1, 2, 7, 33, 75, 1000] {
                let sum = (0..n)
                    .step_by(c as usize)
                    .map(|x| u64::from((x + c + r).min(n) - x.saturating_sub(r)))
                    .sum::<u64>();
                let cost = tile_cost(n, n, r, c, c);
                assert_eq!(cost.expanded_pixels, sum * sum);
                assert_eq!(cost.row_io, (sum + u64::from(n)) * u64::from(n.div_ceil(c)));
            }
        }
    }
}

#[test]
fn cache_hit_can_pay_for_verification_but_cold_work_never_grows() {
    let grid = |w| TilePlan {
        width: w,
        rows: 512,
        expanded_width: w + 200,
        expanded_rows: 712,
        estimated_bytes: 0,
        whole: false,
    };
    let normal = grid(768);
    let warm = grid(683);
    assert!(!optional_plan_admitted(6144, 8192, 100, normal, warm));
    assert!(hit_work_is_bounded(6144, 8192, 100, normal, warm));
    assert!(!hit_work_is_bounded(6144, 8192, 100, normal, grid(682)));
}

#[test]
fn export_for_every_catalog_stock_and_negative_paper() {
    let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let mut direct = 0;
    let mut prints = 0;
    let mut reversal = 0;
    let mut media = 0;
    for stock in profile_catalog::catalog().profiles {
        if !FILMS.contains(&stock.id.as_str()) {
            continue;
        }
        let film = load_profile_by_name(&data, &stock.id).unwrap();
        if profile_catalog::is_reversal(&stock.id) {
            reversal += 1;
        }
        for (route, id) in std::iter::once(("direct", stock.default_paper.as_str()))
            .chain(PAPERS.iter().map(|&p| ("print", p)))
        {
            if !profile_catalog::valid_route(&stock.id, id, route) {
                continue;
            }
            let paper = load_profile_by_name(&data, id).unwrap();
            let mut m = MobileParams::default();
            m.mode = "export".into();
            m.film_stock = stock.id.clone();
            m.paper_stock = id.into();
            m.output_route = route.into();
            m.memory_budget_mi_b = 512;
            m.validate().unwrap();
            let p = m.runtime_for_film(&film);
            let pipe = Pipeline::new(film.clone(), paper, p.clone())
                .with_params(p)
                .with_export_optics();
            assert_eq!(pipe.params.io.scan_film, route == "direct");
            for mm in [8., 35., 120.] {
                let pitch = mm * 1000. / 8192.;
                let (a, b) = pipe.gpu_split_halo_pixels(pitch);
                assert_eq!(a + b - 2, pipe.gpu_preview_halo_pixels(pitch));
                let front = if pipe.params.film_render.halation.back_reflection {
                    let mut helper = pipe.clone();
                    helper.params.camera.film_format_mm = mm;
                    helper.gpu_scattered_raw_halo(6144, 8192)
                } else {
                    a
                };
                for r in [front, b] {
                    let plan = tile_plan(6144, 8192, r, 512, 128 << 20, 0).unwrap();
                    assert!(plan.width > 1 && plan.rows > 1 && plan.estimated_bytes <= 512 << 20);
                }
            }
            if route == "print" {
                prints += 1;
            } else {
                direct += 1;
            }
        }
    }
    for (stock, paper, route) in [
        ("none", "none", "direct"),
        ("none", PAPERS[0], "print"),
        (FILMS[0], "none", "direct"),
    ] {
        let mut p = MobileParams::default();
        p.mode = "export".into();
        p.film_stock = stock.into();
        p.paper_stock = paper.into();
        p.output_route = route.into();
        p.validate().unwrap();
        crate::mobile::plan_export(6144, 8192, &p).unwrap();
        media += 1;
    }
    eprintln!("EXPORT_PRODUCTS direct={direct} print={prints} reversal={reversal} omitted={media}");
    assert_eq!(direct, FILMS.len());
    assert_eq!(prints, (direct - reversal) * PAPERS.len());
    assert_eq!((direct, prints, reversal), (123, 930, 30));
}

#[test]
fn export_filter_pitch_matrix_admits_bounded_print_taps_in_both_orientations() {
    let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let mut plans = HashMap::new();
    let mut cases = 0;
    let mut staged = 0;
    let mut worst = (0, 0);
    let filters = [
        "off",
        "black_pro_mist",
        "glimmerglass",
        "pro_mist",
        "cinebloom",
    ];
    let budget = 512;
    let binding = 128 << 20;
    for stock in profile_catalog::catalog().profiles {
        if !FILMS.contains(&stock.id.as_str()) {
            continue;
        }
        let film = load_profile_by_name(&data, &stock.id).unwrap();
        let paper = load_profile_by_name(&data, &stock.default_paper).unwrap();
        for route in ["direct", "print"] {
            if !profile_catalog::valid_route(&stock.id, &stock.default_paper, route) {
                continue;
            }
            let mut m = MobileParams::default();
            m.mode = "export".into();
            m.memory_budget_mi_b = budget;
            m.film_stock = stock.id.clone();
            m.paper_stock = stock.default_paper.clone();
            m.output_route = route.into();
            let p = m.runtime_for_film(&film);
            let mut pipe = Pipeline::new(film.clone(), paper.clone(), p.clone())
                .with_params(p)
                .with_export_optics();
            for lens in filters {
                for print in filters {
                    if route == "direct" && print != "off" {
                        continue;
                    }
                    m.diffusion_filter = lens.into();
                    m.print_diffusion_filter = print.into();
                    let p = m.runtime_for_film(&film);
                    pipe.params.camera.diffusion_filter = p.camera.diffusion_filter;
                    pipe.params.enlarger.diffusion_filter = p.enlarger.diffusion_filter;
                    for mm in (0..=200).map(|n| 8. + 112. * n as f32 / 200.).chain([35.]) {
                        let pitch = mm * 1000. / 8192.;
                        pipe.params.camera.film_format_mm = mm;
                        pipe.params.camera.pixel_size_um_override = Some(pitch);
                        let (prefix, suffix) = pipe.gpu_split_halo_pixels(pitch);
                        let halo = pipe.banded_halo_pixels(pitch);
                        let physical = pipe.params.film_render.halation.back_reflection;
                        let front = if physical {
                            pipe.gpu_scattered_raw_halo(6144, 8192)
                        } else {
                            prefix
                        };
                        for (w, h) in [(6144, 8192), (8192, 6144)] {
                            let (a, b) = pipe.gpu_diffusion_plans(w, h);
                            let key = |f: &Option<spektrafilm_gpu::DiffusionGpuPlan>| {
                                f.as_ref().map(|v| {
                                    (
                                        v.small_w,
                                        v.small_h,
                                        v.d,
                                        v.sigmas
                                            .iter()
                                            .map(|s| (3. * s).ceil().min(256.) as u32)
                                            .max()
                                            .unwrap_or_default(),
                                    )
                                })
                            };
                            let psf = pipe.gpu_halation_working_bytes(w, h).unwrap();
                            let k = (w, h, front, suffix, halo, key(&a), key(&b), psf, route);
                            let (defer, cost, count) = *plans.entry(k).or_insert_with(|| {
                                let layout = prepass_layout(
                                    &pipe,
                                    [w, h],
                                    halo,
                                    budget,
                                    binding,
                                    [&a, &b],
                                    None,
                                    || Some(u64::MAX),
                                )
                                .unwrap();
                                let tap = if b.is_none() {
                                    0
                                } else if layout.defer_print {
                                    suffix
                                } else {
                                    halo
                                };
                                let plan = |r, bytes| {
                                    let p = tile_plan(w, h, r, budget, binding, bytes)
                                        .unwrap_or_else(|_| {
                                            panic!(
                                                "{} {mm} {lens} {print} {w}x{h} r={r} {layout:?}",
                                                stock.id
                                            )
                                        });
                                    assert!(
                                        p.estimated_bytes <= 512 << 20 && p.width > 1 && p.rows > 1
                                    );
                                    tile_cost(w, h, r, p.width, p.rows)
                                };
                                let c = plan(tap, layout.fields_bytes);
                                if layout.disk_diffusion {
                                    for (x, y, _, radius) in
                                        [key(&a), key(&b)].into_iter().flatten()
                                    {
                                        let tile =
                                            spektrafilm_core::pipeline::disk_diffusion::plan(
                                                x,
                                                y,
                                                radius,
                                                budget,
                                                binding,
                                                layout.disk_reservation,
                                            )
                                            .unwrap();
                                        assert!(tile.estimated_bytes <= 512 << 20);
                                    }
                                }
                                let window = |x: &Option<spektrafilm_gpu::DiffusionGpuPlan>| {
                                    x.as_ref().map_or(0, |v| {
                                        let n = u64::from(v.small_w) * u64::from(v.small_h);
                                        (if layout.disk_diffusion {
                                            n.min(layout.disk_window_pixels)
                                        } else {
                                            n
                                        }) * 36
                                    })
                                };
                                let inline = std::mem::size_of::<
                                    spektrafilm_core::pipeline::DiffusionScatteredFields,
                                >() as u64;
                                plan(
                                    front,
                                    psf + inline
                                        + window(&a)
                                        + if layout.defer_print { 0 } else { window(&b) },
                                );
                                plan(suffix, inline + window(&b));
                                (layout.defer_print, c.expanded_pixels, c.tiles)
                            });
                            cases += 1;
                            staged += usize::from(defer);
                            worst = (worst.0.max(cost), worst.1.max(count));
                            assert!(
                                cost < 10 * u64::from(w) * u64::from(h),
                                "{} {mm} {lens} {print} {w}x{h} {defer} {cost} {count}",
                                stock.id
                            );
                        }
                    }
                }
            }
        }
    }
    eprintln!(
        "EXPORT_GRID cases={cases} unique={} staged={staged} maxExpanded={} maxTaps={}",
        plans.len(),
        worst.0,
        worst.1
    );
    assert_eq!(cases, 2 * 593880);
    assert!(staged > 0);
}
