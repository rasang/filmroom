//! From native/: cargo run --release --locked -p film-engine --features precision-f64
//! --example picker_print -- ../app/src/main/assets/picker-print.lut [reference-directory]
//!
//! FRP2, big endian. The film stage stores log2 exposure *at the paper*, not
//! CMY density. Film, paper, neutral filters and light source are a joint
//! calibration. Only the downstream response is shared across paper matches.
//! The header is the magic followed by four bytes for input edge, scanner
//! edge, paper count and combination count. IDs are length-prefixed ASCII.
//! Each paper stores three 1025-point Q8 density axes (-16 to +16 EV) then
//! a scanner cube. Each combination stores a paper index, 33 signed i16
//! compensation entries and an offset unsigned cube of paper exposures.
//! Both exposure records use 1/1024 EV units. Both cubes store per-channel
//! wrapping deltas of interleaved triples, with red changing fastest.
use film_engine::{mobile::MobileParams, profile_catalog};
use spektrafilm_core::{
    enlarger,
    pipeline::{Pipeline, PreparedStreamedFinish},
    profile::load_profile_by_name,
    stages::filming,
};
use spektrafilm_gpu::cpu_backend::CpuBackend;
use spektrafilm_math::{image::ImageBuf, precision::{from_f32, from_f64}};
use std::{env, fs, path::Path};

const EDGE: usize = 17;
const SCAN: usize = 33;
const KNOTS: usize = 1025;
const UNIT: f64 = 1024.;

fn linear(v: usize) -> f32 {
    let x = v as f32 / (EDGE - 1) as f32;
    if x <= 0.04045 { x / 12.92 } else { ((x + 0.055) / 1.055).powf(2.4) }
}

fn encode(v: f32) -> u8 {
    assert!(v.is_finite());
    let x = v.clamp(0., 1.);
    let y = if x <= 0.0031308 { 12.92 * x } else { 1.055 * x.powf(1. / 2.4) - 0.055 };
    (255. * y).round() as u8
}

fn put_name(dst: &mut Vec<u8>, name: &str) {
    assert!(name.is_ascii() && !name.is_empty());
    dst.push(u8::try_from(name.len()).unwrap());
    dst.extend_from_slice(name.as_bytes());
}

fn paper_table(finish: &PreparedStreamedFinish, dst: &mut Vec<u8>) {
    // Resolve each channel's measured development curve (including the paper
    // model) before sampling the scanner. This spends the 3D resolution on
    // actual densities rather than on long flat tails in log exposure.
    let samples = (0..KNOTS)
        .flat_map(|i| [from_f64(2f64.powf(i as f64 / 32. - 16.)); 3])
        .collect();
    let raw = ImageBuf::from_data(KNOTS as u32, 1, samples);
    let curves = finish.develop_print_raw_chunk(&raw, &CpuBackend).unwrap();
    let mut axis = [[0.; SCAN]; 3];
    for (c, steps) in axis.iter_mut().enumerate() {
        let values = curves.data.iter().skip(c).step_by(3).map(|&v| v as f64);
        let lo = values.clone().fold(f64::INFINITY, f64::min);
        let hi = values.clone().fold(f64::NEG_INFINITY, f64::max);
        let width = hi - lo;
        for v in values {
            assert!(v.is_finite());
            let coord = if width > 0. { (v - lo) / width } else { 0. };
            let fixed = (coord * ((SCAN - 1) * 256) as f64).round() as u16;
            dst.extend_from_slice(&fixed.to_be_bytes());
        }
        *steps = std::array::from_fn(|i| lo + width * i as f64 / (SCAN - 1) as f64);
    }
    let densities = (0..SCAN.pow(3)).flat_map(|i| {
        [axis[0][i % SCAN], axis[1][i / SCAN % SCAN], axis[2][i / SCAN / SCAN]].map(from_f64)
    }).collect();
    let chart = ImageBuf::from_data((SCAN * SCAN) as u32, SCAN as u32, densities);
    let rgb = finish.scan_print_density_chunk_unclipped(&chart).unwrap();
    let mut prev = [0u8; 3];
    for (i, v) in rgb.data.into_iter().enumerate() {
        let sample = encode(v as f32);
        dst.push(sample.wrapping_sub(prev[i % 3]));
        prev[i % 3] = sample;
    }
}

// Camera exposure compensation changes the paper's middle grey multiplier.
// Mirror Pipeline::new_with_spectral for the default normalized print route.
// Auto-metered EV modifies only the input and never indexes this table.
fn compensation(pipe: &Pipeline, dst: &mut Vec<u8>) {
    if pipe.film.is_omitted() {
        dst.extend_from_slice(&[0; 33 * 2]);
        return;
    }
    let sensitivity: Vec<[f64; 3]> = pipe.print.log_sensitivity_f64().iter().map(|row| {
        std::array::from_fn(|c| {
            let x = 10f64.powf(row[c]);
            if x.is_nan() { 0. } else { x }
        })
    }).collect();
    for i in -16..=16 {
        let ev = f64::from(i) / 4.;
        let raw = enlarger::midgray_raw_hanatos(
            pipe.tc_lut().unwrap(),
            pipe.front_illuminant_spd(),
            pipe.params.settings.use_cat16,
            2f64.powf(ev),
        );
        let density = enlarger::midgray_density_spectral_from_raw(raw, &pipe.film, &pipe.params);
        let factor = enlarger::compute_exposure_factor(&density, pipe.print_illuminant_slice(), &sensitivity);
        let delta = (factor / pipe.print_exposure_factor()).log2() * UNIT;
        assert!(delta.is_finite() && delta.abs() < 32767.);
        if i == 0 {
            assert_eq!(delta.round(), 0.);
        }
        dst.extend_from_slice(&(delta.round() as i16).to_be_bytes());
    }
}

fn main() {
    assert!(cfg!(feature = "precision-f64"), "Regenerate with --features precision-f64");
    let mut args = env::args().skip(1);
    let target = args.next().expect("output LUT path");
    let reference = args.next();
    if let Some(folder) = &reference { fs::create_dir_all(folder).unwrap(); }
    let data = fs::canonicalize("data").unwrap();
    let values = (0..EDGE.pow(3)).flat_map(|i| {
        [i % EDGE, i / EDGE % EDGE, i / EDGE / EDGE].map(|v| from_f32(linear(v)))
    }).collect();
    let grid = ImageBuf::from_data((EDGE * EDGE) as u32, EDGE as u32, values);
    let mut papers = Vec::<String>::new();
    let mut paper_bytes = vec![];
    let mut film_bytes = vec![];
    let mut films: Vec<_> = profile_catalog::catalog().profiles.into_iter()
        .filter(|s| s.kind == "negative" && s.default_route == "print")
        .map(|s| (s.id, s.default_paper)).collect();
    films.push(("none".into(), MobileParams::default().paper_stock));
    for (film, paper) in &films {
        // Same pointwise defaults as the zero-EV film-picker.lut bake.
        let mut p = MobileParams::default();
        p.film_stock = film.clone();
        p.paper_stock = paper.clone();
        p.use_gpu = false;
        p.grain_amount = 0.;
        p.scatter_amount = 0.;
        p.dir_diffusion_um = 0.;
        if film == "cinestill_800t" {
            p.film_format_mm = 120.;
            p.halation_size = 0.25;
        } else {
            p.halation_amount = 0.;
        }
        let negative = load_profile_by_name(&data, film).unwrap();
        let print = load_profile_by_name(&data, paper).unwrap();
        let params = p.preview_runtime_for_film(&negative);
        let pipe = Pipeline::new_with_spectral(negative, print, params, &data).unwrap();
        let finish = pipe.prepare_streamed_finish(&CpuBackend).unwrap();
        let index = papers.iter().position(|id| id == paper).unwrap_or_else(|| {
            put_name(&mut paper_bytes, paper);
            paper_table(&finish, &mut paper_bytes);
            papers.push(paper.clone());
            papers.len() - 1
        });
        put_name(&mut film_bytes, film);
        film_bytes.push(u8::try_from(index).unwrap());
        compensation(&pipe, &mut film_bytes);
        let log = filming::expose(
            &grid, &pipe.film, &pipe.params, &CpuBackend, pipe.tc_lut(),
            None, pipe.front_illuminant_spd(), finish.filming_exposure_correction,
        );
        let density = if pipe.film.is_omitted() {
            log
        } else {
            filming::develop(&log, &pipe.film, &pipe.params, &CpuBackend)
        };
        let raw = finish.expose_print_raw_chunk(&density).unwrap();
        let mut prev = [0u16; 3];
        for (i, &v) in raw.data.iter().enumerate() {
            assert!(v.is_finite() && v >= 0.);
            // Values beyond this interval reach a flat paper tail even at ±4 EV.
            let fixed = (((v as f64).log2() + 16.) * UNIT).round().clamp(0., 32767.) as u16;
            film_bytes.extend_from_slice(&fixed.wrapping_sub(prev[i % 3]).to_be_bytes());
            prev[i % 3] = fixed;
        }
        if let Some(folder) = &reference {
            // Native oracle using unquantized linear exposure and the exact
            // measured development and scanner, independent of the FRP2 tables.
            for ev in [-4., -1., -0.5, 0., 0.75, 1., 4.] {
                let mut scaled = raw.clone();
                for x in &mut scaled.data { *x *= from_f64(2f64.powf(ev)); }
                let developed = finish.develop_print_raw_chunk(&scaled, &CpuBackend).unwrap();
                let output = finish.scan_print_density_chunk_unclipped(&developed).unwrap();
                let rgb: Vec<u8> = output.data.into_iter().map(|v| encode(v as f32)).collect();
                fs::write(Path::new(folder).join(format!("{film}.{ev}.rgb")), rgb).unwrap();
            }
        }
        eprintln!("{film} {paper}");
    }
    let mut bytes = b"FRP2".to_vec();
    bytes.extend([
        EDGE as u8, SCAN as u8,
        u8::try_from(papers.len()).unwrap(), u8::try_from(films.len()).unwrap(),
    ]);
    bytes.extend(paper_bytes);
    bytes.extend(film_bytes);
    fs::write(target, &bytes).unwrap();
    println!("{} combinations, {} papers, {} bytes", films.len(), papers.len(), bytes.len());
}
