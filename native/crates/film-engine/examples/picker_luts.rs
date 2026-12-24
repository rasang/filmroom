//! From native/: cargo run --release --locked -p film-engine --features precision-f64 --example picker_luts
//! Only the expanded picker consumes these SDR swatches. No shared editor or export state.
use film_engine::{mobile, profile_catalog};
use std::{fs, io::Write};

const EDGE: usize = 17;
fn linear(v: usize) -> f32 {
    let x = v as f32 / (EDGE - 1) as f32;
    if x <= 0.04045 {
        x / 12.92
    } else {
        ((x + 0.055) / 1.055).powf(2.4)
    }
}
fn encode(v: f32) -> u8 {
    assert!(v.is_finite());
    let x = v.clamp(0., 1.);
    let v = if x <= 0.0031308 {
        12.92 * x
    } else {
        1.055 * x.powf(1. / 2.4) - 0.055
    };
    (255. * v).round() as u8
}

fn main() {
    let data = fs::canonicalize("data").unwrap();
    let id = mobile::create(data.to_str().unwrap()).unwrap();
    let engine = mobile::get(id).unwrap();
    let grid: Vec<_> = (0..EDGE.pow(3))
        .flat_map(|i| [i % EDGE, i / EDGE % EDGE, i / EDGE / EDGE].map(linear))
        .collect();
    let films: Vec<_> = profile_catalog::catalog()
        .profiles
        .into_iter()
        .filter(|s| matches!(&*s.kind, "negative" | "reversal"))
        .collect();
    // Header, edge + count, then length-prefixed stock IDs and interleaved RGB deltas.
    // The APK's deflater compresses per-channel differences substantially better.
    let mut bytes = b"FRP1".to_vec();
    bytes.push(EDGE as u8);
    bytes.push(u8::try_from(films.len()).unwrap());
    for s in films {
        let mut p = mobile::MobileParams::default();
        p.film_stock = s.id;
        p.paper_stock = s.default_paper;
        p.output_route = s.default_route;
        p.use_gpu = false;
        // A grid contains unrelated neighbors. Suppress spatial effects, preserving the
        // 800T highlight response with its tightest optical footprint on a wide gate.
        p.grain_amount = 0.;
        p.scatter_amount = 0.;
        p.dir_diffusion_um = 0.;
        if p.film_stock == "cinestill_800t" {
            p.film_format_mm = 120.;
            p.halation_size = 0.25;
        } else {
            p.halation_amount = 0.;
        }
        let result =
            mobile::render(&engine, 0, &grid, (EDGE * EDGE) as u32, EDGE as u32, &p).unwrap();
        assert_eq!(result.pixels.len(), grid.len());
        bytes.push(u8::try_from(p.film_stock.len()).unwrap());
        bytes.extend_from_slice(p.film_stock.as_bytes());
        let mut prev = [0u8; 3];
        for (i, v) in result.pixels.into_iter().enumerate() {
            let channel = &mut prev[i % 3];
            let next = encode(v);
            bytes.push(next.wrapping_sub(*channel));
            *channel = next;
        }
    }
    mobile::destroy(id);
    let mut file = fs::File::create("../app/src/main/assets/film-picker.lut").unwrap();
    file.write_all(&bytes).unwrap();
    println!("{} stocks, {} bytes", bytes[5], bytes.len());
}
