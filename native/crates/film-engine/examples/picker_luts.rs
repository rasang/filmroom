//! From native/: cargo run --release --locked -p film-engine --features precision-f64 --example picker_luts
//! Append -- --dir to generate the optional DIR-response bank, leaving FRP1 intact.
//! Append -- --scan for manually scanned negative stocks with or without paper.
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
    let mode = std::env::args().nth(1);
    let dir = mode.as_deref() == Some("--dir");
    let scan = mode.as_deref() == Some("--scan");
    if scan || dir {
        assert!(cfg!(feature = "precision-f64"));
    }
    let data = fs::canonicalize("data").unwrap();
    let id = mobile::create(data.to_str().unwrap()).unwrap();
    let engine = mobile::get(id).unwrap();
    let grid: Vec<_> = (0..EDGE.pow(3))
        .flat_map(|i| [i % EDGE, i / EDGE % EDGE, i / EDGE / EDGE].map(linear))
        .collect();
    let films: Vec<_> = profile_catalog::catalog()
        .profiles
        .into_iter()
        .filter(|s| s.kind == "negative" || (!scan && s.kind == "reversal"))
        .collect();
    // Header, edge + count, then length-prefixed stock IDs and interleaved RGB deltas.
    // The APK's deflater compresses per-channel differences substantially better.
    let mut bytes = if scan {
        b"FRN1"
    } else if dir {
        b"FRD1"
    } else {
        b"FRP1"
    }
    .to_vec();
    bytes.push(if dir || scan { 9 } else { EDGE as u8 });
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
        bytes.push(u8::try_from(p.film_stock.len()).unwrap());
        bytes.extend_from_slice(p.film_stock.as_bytes());
        if scan {
            // Negatives scanned directly retain their physical orange/silver
            // base. Without paper the scanner converts them back to positives.
            p.output_route = "direct".to_owned();
            let mut reference = Vec::new();
            for omit_paper in [false, true] {
                if omit_paper {
                    p.paper_stock = "none".to_owned();
                }
                for amount in [0., 1., 2.] {
                    p.dir_amount = amount;
                    let sample =
                        mobile::render(&engine, 0, &grid, (EDGE * EDGE) as u32, EDGE as u32, &p)
                            .unwrap();
                    let mut prev = [0u8; 3];
                    for i in 0..9_usize.pow(3) {
                        let j = 2 * (i % 9 + EDGE * (i / 9 % 9 + EDGE * (i / 81)));
                        for (c, code) in prev.iter_mut().enumerate() {
                            let value = encode(sample.pixels[j * 3 + c]);
                            bytes.push(value.wrapping_sub(*code));
                            *code = value;
                        }
                    }
                    if amount == 1. {
                        reference.extend(sample.pixels.iter().copied().map(encode));
                    }
                }
            }
            if let Some(folder) = std::env::args().nth(2) {
                fs::create_dir_all(&folder).unwrap();
                fs::write(std::path::Path::new(&folder).join(&p.film_stock), reference).unwrap();
            }
            eprintln!("{}", p.film_stock);
            continue;
        }
        let result =
            mobile::render(&engine, 0, &grid, (EDGE * EDGE) as u32, EDGE as u32, &p).unwrap();
        assert_eq!(result.pixels.len(), grid.len());
        if dir {
            // Same-layer / interlayer DIR strengths. (1,1) is the existing
            // FRP1 cube. Store RGB differences on every second lattice point
            // rather than duplicating the absolute film response. The extra
            // diagonal sample follows the non-linearity at reduced saturation.
            let anchors = [
                (0., 0.),
                (1., 0.),
                (2., 0.),
                (0., 1.),
                (2., 1.),
                (0., 2.),
                (1., 2.),
                (2., 2.),
                (0.5, 0.5),
            ];
            let mut reference = Vec::new();
            for (same, inter) in anchors {
                p.dir_same_layer = same;
                p.dir_inter_layer = inter;
                let sample =
                    mobile::render(&engine, 0, &grid, (EDGE * EDGE) as u32, EDGE as u32, &p)
                        .unwrap();
                if same == 0.5 {
                    reference.extend(sample.pixels.iter().copied().map(encode));
                }
                for i in 0..9_usize.pow(3) {
                    let j = 2 * (i % 9 + EDGE * (i / 9 % 9 + EDGE * (i / 81)));
                    for c in 0..3 {
                        let k = j * 3 + c;
                        bytes.push(encode(sample.pixels[k]).wrapping_sub(encode(result.pixels[k])));
                    }
                }
            }
            if let Some(folder) = std::env::args().nth(2) {
                fs::create_dir_all(&folder).unwrap();
                fs::write(std::path::Path::new(&folder).join(&p.film_stock), reference).unwrap();
            }
            eprintln!("{}", p.film_stock);
            continue;
        }
        let mut prev = [0u8; 3];
        for (i, v) in result.pixels.into_iter().enumerate() {
            let channel = &mut prev[i % 3];
            let next = encode(v);
            bytes.push(next.wrapping_sub(*channel));
            *channel = next;
        }
    }
    mobile::destroy(id);
    let target = if scan {
        "picker-scan.lut"
    } else if dir {
        "picker-dir.lut"
    } else {
        "film-picker.lut"
    };
    let mut file = fs::File::create(format!("../app/src/main/assets/{target}")).unwrap();
    file.write_all(&bytes).unwrap();
    println!("{} stocks, {} bytes", bytes[5], bytes.len());
}
