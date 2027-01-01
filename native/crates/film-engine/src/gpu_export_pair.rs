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
    fs::remove_dir_all(dir.join("checkpoint")).unwrap();
    fs::remove_file(input).unwrap();
}
