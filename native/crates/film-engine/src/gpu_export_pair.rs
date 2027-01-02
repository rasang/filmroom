//! Same-grid cold native benchmark, usable unmodified with the previous
//! engine. It includes the source checksum and checkpoint, not Android UI,
//! source decoding, image encoding or MediaStore. Never use it as phone time.
use super::*;

#[test]
#[ignore = "Serial comparison between two binaries, each with its own fresh job and scratch"]
fn paired_cold_export_fixture() {
    let stock = std::env::var("FILMROOM_TRIAL_STOCK").unwrap_or("cinestill_800t".into());
    let (paper_id, route, mm) = match stock.as_str() {
        "cinestill_800t" => ("kodak_2383", "print", 35.),
        "kodak_trix" => ("kodak_2302", "direct", 8.),
        "kodak_portra_400" | "kodak_gold_200" => ("kodak_portra_endura", "print", 35.),
        "fujifilm_velvia_100" => ("kodak_portra_endura", "direct", 35.),
        _ => panic!("unknown test stock"),
    };
    let dir =
        PathBuf::from(std::env::var_os("FILMROOM_TRIAL_DIR").expect("private output directory"));
    fs::create_dir(&dir).unwrap();
    let data = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    let (w, h) = if std::env::var_os("FILMROOM_TRIAL_50MP").is_some() {
        (6144u32, 8192u32)
    } else {
        (1536, 2048)
    };
    let input = dir.join("input");
    let output = dir.join("output");
    let mut source = File::create_new(&input).unwrap();
    let mut row = vec![0f32; w as usize * 3];
    for y in 0..h {
        for (x, rgb) in row.chunks_exact_mut(3).enumerate() {
            let x = x as u32;
            let v = ((x + 3 * y) % 251) as f32 / 255.;
            let sky = if y < h / 5 { 2.5 } else { 0.7 };
            let ramp = (x as f32 / w as f32).powi(2);
            let edge = if (x / 479 + y / 317) % 2 == 0 {
                0.01
            } else {
                1.
            };
            let samples = [
                ramp * sky + 0.002,
                v * edge,
                if x % 257 == 0 {
                    3.9
                } else {
                    ramp * 0.8 + v * 0.2
                },
            ];
            for (a, b) in rgb.iter_mut().zip(samples) {
                *a = f32::from_bits(b.to_bits().to_le());
            }
        }
        source.write_all(bytemuck::cast_slice(&row)).unwrap();
    }
    source.sync_all().unwrap();
    drop(source);
    let mut m = crate::mobile::MobileParams::default();
    m.mode = "export".into();
    m.memory_budget_mi_b = 512;
    m.film_stock = stock.clone();
    m.paper_stock = paper_id.into();
    m.output_route = route.into();
    m.film_format_mm = mm;
    // Preserve the forced split comparison for old binaries. The optional
    // ordinary-film run exercises the same automatic plan as the app.
    let ordinary = std::env::var_os("FILMROOM_TRIAL_STANDARD").is_some();
    m.diffusion_filter = if ordinary { "off" } else { "black_pro_mist" }.into();
    m.diffusion_strength = 0.5;
    m.auto_exposure = true;
    let load = |s: &str| spektrafilm_core::profile::load_profile_by_name(&data, s).unwrap();
    let film = load(&stock);
    let paper = load(paper_id);
    let mut p = m.runtime_for_film(&film);
    p.camera.pixel_size_um_override = Some(mm as f32 * 1000. / 8192.);
    // The streaming entry point sets this origin before the export.
    // Without it the forced-split harness samples a different grain
    // realization from the phone. Leave the historical small benchmark
    // unchanged since it compares timed jobs with its original fixture.
    if (w, h) == (6144, 8192) {
        p.film_render.grain.coordinate_origin = Some([0, 0]);
    }
    let pool = rayon::ThreadPoolBuilder::new()
        .num_threads(4)
        .build()
        .unwrap();
    let metrics = pool.install(|| {
        let mut progress = crate::streamed_progress::Reporter::new(|_| {});
        export_with_split(
            &p,
            &stock,
            paper_id,
            &film,
            &paper,
            &data,
            &input,
            &output,
            Some(&dir.join("checkpoint")),
            w,
            h,
            512,
            0.,
            &mut || false,
            &mut progress,
            (!ordinary).then_some(true),
        )
        .unwrap()
    });
    assert!(metrics.gpu.active);
    assert!(metrics.spatial_peak_explicit_buffer_bytes <= 512 << 20);
    assert_eq!(
        output.metadata().unwrap().len(),
        u64::from(w) * u64::from(h) * 12
    );
    eprintln!(
        "EXPORT_TRIAL {stock} {w}x{h} {}",
        serde_json::to_string(&metrics).unwrap()
    );
    // The small forced-split timing case deliberately uses a different
    // physical pitch. Only the original grid models this export exactly.
    if (w, h) == (6144, 8192) {
        verify_original(&data, &dir, &input, &output, m, metrics.metered_ev.unwrap());
    }
    fs::remove_dir_all(dir.join("checkpoint")).unwrap();
    fs::remove_file(input).unwrap();
}

/// Compare against the actual RGB32F file, including the one-pixel display
/// gutters. The ordinary catalog test cannot exercise the 50 MP banded PSF.
fn verify_original(
    data: &Path, dir: &Path, source: &Path, export: &Path,
    mut params: crate::mobile::MobileParams, ev: f32,
) {
    use crate::detail::{CancellationToken, DetailConfig, DetailContext, Rect};
    use crate::mobile::{PreviewMetering, PREVIEW_METERING_ALGORITHM};
    use std::io::{Read, Seek, SeekFrom};
    params.mode = "preview".into();
    params.preview_metering = Some(PreviewMetering {
        algorithm: PREVIEW_METERING_ALGORITHM.into(),
        source_revision: "trial".into(),
        mapping_revision: "oriented-original-v1:snapshot=trial:meter-grid:192x256".into(),
        data_revision: "fixture".into(),
        owner: "trial".into(),
        method: params.metering.clone(),
        width: 192, height: 256, ev,
    });
    let view = Rect { x: 2372, y: 3196, w: 1400, h: 1800 };
    let c = DetailConfig {
        original_grid: true, original_patch_only: true, gpu_attempt: true, region_output: true,
        initial_region: Some(view), width: 6144, height: 8192, params,
        source_revision: "trial".into(),
        mapping_revision: "oriented-original-v1:snapshot=trial:bilinear-center-v1:working".into(),
        data_revision: "fixture".into(), memory_budget_bytes: 551 << 20,
        disk_budget_bytes: 1 << 30, stage_cache_bytes: 32 << 20, spectrum_cache_bytes: 0,
    };
    let token = CancellationToken::new();
    let ctx = DetailContext::build(c, data, source, dir, &token).unwrap();
    assert_eq!(ctx.metered_ev(), Some(ev));
    let grid = ctx.original_grid().unwrap();
    let (w,h) = (grid.core_width, grid.core_height);
    let mut file = File::open(export).unwrap();
    let mut covered = 0;
    let mut samples = 0;
    for row in view.y/h..(view.y+view.h).div_ceil(h) {
        for col in view.x/w..(view.x+view.w).div_ceil(w) {
            let core = Rect { x: col*w, y: row*h, w, h };
            let tile = ctx.render_region(core, &token).unwrap();
            assert_eq!(core, tile.core_rect);
            assert!(!tile.backend.cpu_fallback && tile.backend.actual_backend == "wgpu");
            let area = tile.sample_rect;
            let mut expected = vec![0u8; area.w*12];
            assert_eq!(tile.rgb.len(), area.w*area.h*3);
            for (dy, rgb) in tile.rgb.chunks_exact(area.w*3).enumerate() {
                let offset = ((area.y+dy)*6144+area.x)*12;
                file.seek(SeekFrom::Start(offset as u64)).unwrap();
                file.read_exact(&mut expected).unwrap();
                for (channel, (value, bytes)) in rgb.iter().zip(expected.chunks_exact(4)).enumerate() {
                    assert!(value.is_finite());
                    assert_eq!(value.to_le_bytes().as_slice(), bytes,
                        "export mismatch in {core:?} at row {dy}, sample {channel}");
                }
            }
            samples += tile.rgb.len();
            covered += ((core.x+w).min(view.x+view.w) - core.x.max(view.x))
                * ((core.y+h).min(view.y+view.h) - core.y.max(view.y));
        }
    }
    assert_eq!(covered, view.w*view.h);
    eprintln!("ORIGINAL_RGB32F covered={covered} samples={samples} changed=0");
}
