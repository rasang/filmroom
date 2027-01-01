use film_codecs::{
    develop::Budget,
    export::{ExportParams, encode, srgb},
};
use std::{fs, io::Write, path::PathBuf, sync::atomic::AtomicBool};
fn temp(s: &str) -> PathBuf {
    let p = std::env::temp_dir().join(format!("codec-export-{}-{s}", std::process::id()));
    let _ = fs::remove_file(&p);
    p
}
fn input(name: &str) -> PathBuf {
    let p = temp(name);
    let mut f = fs::File::create(&p).unwrap();
    for _ in 0..(128 * 128) {
        for v in [0.18f32, 0.4, 0.7] {
            f.write_all(&v.to_le_bytes()).unwrap();
        }
    }
    p
}
fn params(format: &str) -> ExportParams {
    ExportParams {
        width: 128,
        height: 128,
        format: format.into(),
        quality: Some(95),
        output_color_space: "sRGB".into(),
        sync_output: true, sdr_ceiling: None,
        budget: Budget::default(),
    }
}
#[test]
fn tiff16_numeric_roundtrip_and_icc() {
    let i = input("tiff-input");
    let o = temp("out.tif");
    let r = encode(&i, &o, &params("TIFF16"), &AtomicBool::new(false)).unwrap();
    assert_eq!(r.bit_depth, 16);
    let mut d = ::tiff::decoder::Decoder::new(fs::File::open(&o).unwrap()).unwrap();
    assert_eq!(d.dimensions().unwrap(), (128, 128));
    let icc = d.get_tag_u8_vec(::tiff::tags::Tag::IccProfile).unwrap();
    assert!(moxcms::ColorProfile::new_from_slice(&icc).is_ok());
    let data = match d.read_image().unwrap() {
        ::tiff::decoder::DecodingResult::U16(p) => p,
        _ => panic!(),
    };
    for p in data.chunks_exact(3) {
        for (a, b) in p.iter().zip([0.18, 0.4, 0.7]) {
            assert!((*a as f32 / 65535. - srgb(b)).abs() < 2. / 65535.);
        }
    }
    fs::remove_file(i).unwrap();
    fs::remove_file(o).unwrap();
}
#[test]
fn jpeg_signed_zero_clipping_and_invalid_samples() {
    let input = temp("edge-channels.rgb");
    let output = temp("edge-channels.jpg");
    let p = params("JPEG");
    let cancel = AtomicBool::new(false);
    let mut samples = vec![0f32; (p.width * p.height * 3) as usize];
    samples[..9].copy_from_slice(&[
        0., -0., 1.,
        f32::from_bits(1), -f32::from_bits(1), f32::from_bits(1f32.to_bits() + 1),
        -0.5, 0.0031308, 2.,
    ]);
    let write = |values: &[f32]| {
        let bytes: Vec<_> = values.iter().flat_map(|v| v.to_le_bytes()).collect();
        fs::write(&input, bytes).unwrap();
    };
    write(&samples);
    let report = encode(&input, &output, &p, &cancel).unwrap();
    assert_eq!(report.clipped_samples, 4);
    fs::remove_file(&output).unwrap();
    for bad in [f32::INFINITY, f32::NEG_INFINITY, f32::NAN, -f32::NAN] {
        *samples.last_mut().unwrap() = bad;
        write(&samples);
        assert_eq!(encode(&input, &output, &p, &cancel).unwrap_err().code, "INVALID_INPUT");
        assert!(!output.exists());
    }
    fs::remove_file(input).unwrap();
}

#[test]
fn jpeg_is_baseline_dimensions_color_and_icc() {
    let i = input("jpeg-input");
    let o = temp("out.jpg");
    encode(&i, &o, &params("JPEG"), &AtomicBool::new(false)).unwrap();
    let bytes = fs::read(&o).unwrap();
    assert!(bytes.windows(2).any(|x| x == [0xff, 0xc0]));
    assert!(!bytes.windows(2).any(|x| x == [0xff, 0xc2]));
    assert!(bytes.windows(12).any(|x| x == b"ICC_PROFILE\0"));
    let image = rawler_image_decode(&bytes);
    assert_eq!(image.len(), 128 * 128 * 3);
    for p in image.chunks_exact(3) {
        for (a, b) in p.iter().zip([0.18, 0.4, 0.7]) {
            assert!((*a as f32 - srgb(b) * 255.).abs() < 4.);
        }
    }
    fs::remove_file(i).unwrap();
    fs::remove_file(o).unwrap();
}
fn rawler_image_decode(bytes: &[u8]) -> Vec<u8> {
    image::load_from_memory_with_format(bytes, image::ImageFormat::Jpeg)
        .unwrap()
        .to_rgb8()
        .into_raw()
}
#[test]
fn cancelled_invalid_float_and_exact_input_length_delete_output() {
    let i = input("bad-input");
    let o = temp("bad-output");
    assert_eq!(
        encode(&i, &o, &params("JPEG"), &AtomicBool::new(true))
            .unwrap_err()
            .code,
        "CANCELLED"
    );
    assert!(!o.exists());
    let mut b = fs::read(&i).unwrap();
    b[0..4].copy_from_slice(&f32::NAN.to_le_bytes());
    fs::write(&i, &b).unwrap();
    for format in ["JPEG", "TIFF16"] {
        assert_eq!(
            encode(&i, &o, &params(format), &AtomicBool::new(false))
                .unwrap_err()
                .code,
            "INVALID_INPUT"
        );
        assert!(!o.exists());
    }
    fs::write(&i, &b[..b.len() - 4]).unwrap();
    assert_eq!(
        encode(&i, &o, &params("JPEG"), &AtomicBool::new(false))
            .unwrap_err()
            .code,
        "INVALID_INPUT"
    );
    assert!(!o.exists());
    fs::remove_file(i).unwrap();
}
#[test]
fn json_params_exact() {
    let p:ExportParams=serde_json::from_str(r#"{"width":128,"height":128,"format":"JPEG","quality":94,"memoryBudgetMiB":128,"diskBudgetBytes":1073741824}"#).unwrap();
    assert_eq!(p.quality, Some(94));
}

#[test]
fn cancel_inflight_jpeg_and_tiff_removes_partial_preserves_input() {
    use std::{
        io::Read,
        sync::{Arc, atomic::Ordering, mpsc::sync_channel},
        thread,
        time::Duration,
    };
    let input = temp("midcancel-input");
    let f = fs::File::create(&input).unwrap();
    f.set_len(2048 * 4096 * 12).unwrap();
    drop(f);
    for format in ["JPEG", "TIFF16"] {
        let output = temp(&format!("midcancel-{format}"));
        let cancelled = Arc::new(AtomicBool::new(false));
        let (i, o, c) = (input.clone(), output.clone(), cancelled.clone());
        let mut p = params(format);
        p.width = 2048;
        p.height = 4096;
        // A fast all-black frame can finish between two 1 ms polls.
        // Rendezvous after actual on-disk output and before the last row,
        // then cancel on this thread while the encoder is still active.
        let (started, first_write) = sync_channel(0);
        let (resume, paused) = sync_channel(0);
        let job = thread::spawn(move || {
            film_codecs::export::encode_with_progress(&i, &o, &p, &c, &|rows, total, finished| {
                if !finished && rows != 0 && rows < total && !c.load(Ordering::Acquire)
                    && fs::metadata(&o).is_ok_and(|m| m.len() >= 4096)
                    && started.send(rows).is_ok()
                {
                    let _ = paused.recv();
                }
            })
        });
        let rows = first_write.recv_timeout(Duration::from_secs(20)).expect("no partial output");
        assert!(rows > 0 && rows < 4096);
        assert!(fs::metadata(&output).unwrap().len() >= 4096);
        cancelled.store(true, Ordering::Release);
        resume.send(()).unwrap();
        assert_eq!(job.join().unwrap().unwrap_err().code, "CANCELLED");
        assert!(!output.exists());
    }
    assert_eq!(fs::metadata(&input).unwrap().len(), 2048 * 4096 * 12);
    let mut f = fs::File::open(&input).unwrap();
    let mut block = [0u8; 65536];
    loop {
        let n = f.read(&mut block).unwrap();
        if n == 0 {
            break;
        }
        assert!(block[..n].iter().all(|b| *b == 0));
    }
    fs::remove_file(input).unwrap();
}

#[test]
fn export_only_84mp_limit_keeps_import_52mp_and_checks_budgets_before_io() {
    assert_eq!(film_codecs::MAX_PIXELS, 52_000_000);
    assert!(film_codecs::validate_dimensions(5311, 9791).is_err()); // 52,000,001
    let missing = temp("never-created");
    let output = temp("limit-reject.jpg");
    for format in ["JPEG", "TIFF16"] {
        let mut p = params(format);
        p.width = 12000;
        p.height = 7001;
        assert_eq!(
            encode(&missing, &output, &p, &AtomicBool::new(false))
                .unwrap_err()
                .code,
            "PIXEL_LIMIT"
        );
        p.width = u32::MAX;
        p.height = u32::MAX;
        assert_eq!(
            encode(&missing, &output, &p, &AtomicBool::new(false))
                .unwrap_err()
                .code,
            "EDGE_LIMIT"
        );
        p.width = 0;
        p.height = 1;
        assert_eq!(
            encode(&missing, &output, &p, &AtomicBool::new(false))
                .unwrap_err()
                .code,
            "INVALID_INPUT"
        );
        p.width = 12000;
        p.height = 7000;
        p.budget.memory_budget_mi_b = 1;
        assert_eq!(
            encode(&missing, &output, &p, &AtomicBool::new(false))
                .unwrap_err()
                .code,
            "MEMORY_BUDGET"
        );
        p.budget.memory_budget_mi_b = 128;
        p.budget.disk_budget_bytes = 1;
        assert_eq!(
            encode(&missing, &output, &p, &AtomicBool::new(false))
                .unwrap_err()
                .code,
            "DISK_BUDGET"
        );
        assert!(!output.exists());
    }
}

#[test]
fn encode_progress_preserves_payload_and_finishes_only_after_sync() {
    use std::cell::RefCell;
    for format in ["JPEG", "TIFF16"] {
        let i = input(&format!("progress-input-{format}"));
        let reference = temp(&format!("progress-reference-{format}"));
        let o = temp(&format!("progress-output-{format}"));
        let p = params(format);
        encode(&i, &reference, &p, &AtomicBool::new(false)).unwrap();
        let events = RefCell::new(Vec::new());
        film_codecs::export::encode_with_progress(
            &i,
            &o,
            &p,
            &AtomicBool::new(false),
            &|done, total, finished| {
                assert!(done <= total);
                assert_eq!(total, p.height);
                if finished {
                    assert!(fs::metadata(&o).unwrap().len() > 0);
                }
                events.borrow_mut().push((done, total, finished));
            },
        )
        .unwrap();
        let events = events.into_inner();
        assert_eq!(events[0], (0, p.height, false));
        assert_eq!(events.last(), Some(&(p.height, p.height, true)));
        assert!(events.windows(2).all(|v| v[0].0 <= v[1].0));
        assert_eq!(events.iter().filter(|v| v.2).count(), 1);
        // Consuming the final JPEG row / writing the final TIFF strip is not completion.
        assert!(events.iter().any(|v| *v == (p.height, p.height, false)));
        assert_eq!(fs::read(&reference).unwrap(), fs::read(&o).unwrap());
        for path in [i, reference, o] {
            fs::remove_file(path).unwrap();
        }
    }
}

#[test]
fn cancelled_progress_never_reports_finished_and_removes_partial() {
    use std::{cell::Cell, sync::atomic::Ordering};
    for format in ["JPEG", "TIFF16"] {
        let i = input(&format!("cancel-progress-input-{format}"));
        let o = temp(&format!("cancel-progress-output-{format}"));
        let cancel = AtomicBool::new(false);
        let finished_seen = Cell::new(false);
        let result = film_codecs::export::encode_with_progress(
            &i,
            &o,
            &params(format),
            &cancel,
            &|done, _, finished| {
                finished_seen.set(finished_seen.get() || finished);
                if done > 0 {
                    cancel.store(true, Ordering::Relaxed);
                }
            },
        );
        assert!(result.is_err());
        assert!(!finished_seen.get());
        assert!(!o.exists());
        fs::remove_file(i).unwrap();
    }
}

#[test]
fn large_jpeg_cancel_and_invalid_late_row_leave_no_partial() {
    use std::sync::atomic::Ordering;
    let i = temp("restart.rgb");
    let o = temp("restart.jpg");
    let mut p = params("JPEG");
    p.width = 1025;
    p.height = 1027;
    let mut bytes = vec![0; p.width as usize * p.height as usize * 12];
    fs::write(&i, &bytes).unwrap();
    let cancel = AtomicBool::new(false);
    let result = film_codecs::export::encode_with_progress(&i, &o, &p, &cancel, &|y, _, done| {
        assert!(!done);
        if y > 0 {
            cancel.store(true, Ordering::Relaxed);
        }
    });
    assert_eq!(result.unwrap_err().code, "CANCELLED");
    assert!(!o.exists());
    let last = bytes.len() - 4;
    bytes[last..].copy_from_slice(&f32::NAN.to_le_bytes());
    fs::write(&i, &bytes).unwrap();
    assert_eq!(encode(&i, &o, &p, &AtomicBool::new(false)).unwrap_err().code, "INVALID_INPUT");
    assert!(!o.exists());
    assert_eq!(fs::read(&i).unwrap(), bytes);
    fs::remove_file(i).unwrap();
}

#[test]
fn sdr_ceiling_is_only_for_jpeg_and_in_the_unit_interval() {
    let i = input("ceiling-input");
    let o = temp("ceiling-output.jpg");
    let cancel = AtomicBool::new(false);
    for (format, value) in [
        ("TIFF16", 0.5), ("JPEG", f32::NAN), ("JPEG", f32::INFINITY),
        ("JPEG", -0.1), ("JPEG", 0.0), ("JPEG", f32::from_bits(1f32.to_bits() + 1)),
    ] {
        let mut p = params(format);
        p.sdr_ceiling = Some(value);
        let e = encode(&i, &o, &p, &cancel).unwrap_err();
        assert_eq!((e.code, e.stage), ("INVALID_INPUT", "admission"));
        assert!(!o.exists());
    }
    let mut p = params("JPEG");
    p.sdr_ceiling = Some(1.0);
    encode(&i, &o, &p, &cancel).unwrap();
    fs::remove_file(o).unwrap();
    fs::remove_file(i).unwrap();
}
