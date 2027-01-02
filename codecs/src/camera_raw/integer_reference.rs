//! Offline checks for host tests which have the complete independent sensor
//! plane in memory. Keep the original, uncorrected whole-frame oracle and
//! compare it to a decoder run with the same lens setting. When the default
//! import has optics, also feed the independently decoded integers through
//! the calibrated strip pipeline and compare all corrected output bytes.
use super::*;
use std::{fs, os::unix::fs::DirBuilderExt, path::PathBuf, sync::atomic::AtomicUsize};

struct Scratch(PathBuf);
impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn same_image(left: &Path, right: &Path, length: u64) {
    let mut a = File::open(left).unwrap();
    let mut b = File::open(right).unwrap();
    assert_eq!(a.metadata().unwrap().len(), length);
    assert_eq!(b.metadata().unwrap().len(), length);
    let mut x = vec![0; 65536];
    let mut y = vec![0; 65536];
    let mut compared = 0;
    while compared < length {
        let n = (length - compared).min(x.len() as u64) as usize;
        a.read_exact(&mut x[..n]).unwrap();
        b.read_exact(&mut y[..n]).unwrap();
        if let Some(i) = x[..n].iter().zip(&y[..n]).position(|(p, q)| p != q) {
            panic!(
                "linear byte {} differs in {:?} and {:?}",
                compared + i as u64,
                left,
                right
            );
        }
        compared += n as u64;
    }
    assert_eq!(compared, length);
}

pub(super) fn verify(
    input: &Path,
    raw: &RawImage,
    uncorrected: &Path,
    default_output: Option<&Path>,
) -> u64 {
    static NEXT: AtomicUsize = AtomicUsize::new(0);
    let path = std::env::temp_dir().join(format!(
        "film-raw-reference-{}-{}",
        std::process::id(),
        NEXT.fetch_add(1, Ordering::Relaxed),
    ));
    fs::DirBuilder::new().mode(0o700).create(&path).unwrap();
    let scratch = Scratch(path);
    let cancel = AtomicBool::new(false);
    let camera = CameraRaw::read(input).unwrap();
    let probe = camera.probe();
    let bytes = probe.output_bytes;
    let mut d = descriptor(raw, probe.source_orientation).unwrap();
    {
        let file = File::open(input).unwrap();
        let source = RawSource::new_from_file(&file, input).unwrap();
        configure_profile(&source, &file, camera.format, raw, &mut d);
    }
    assert_eq!(d.lens, camera.development.lens);
    assert_eq!(d.lens_extras, camera.development.lens_extras);
    assert_eq!(d.lens_profile, camera.development.lens_profile);
    drop(camera);

    let decode_to = |dest: &Path, profile_corrections: bool| {
        let budget = Budget {
            profile_corrections,
            ..Budget::default()
        };
        let (p, admission) = decode(input, dest, &budget, &cancel).unwrap();
        assert_eq!(p.output_bytes, bytes);
        assert_eq!((p.width, p.height), (probe.width, probe.height));
        assert!(admission.estimated_peak_bytes <= 128 * MIB);
    };
    let default_path = scratch.0.join("default.linear");
    let actual = default_output.unwrap_or(&default_path);
    if default_output.is_none() {
        decode_to(actual, true);
    }
    if matches!(d.lens, crate::embedded_lens::LensStatus::Missing)
        && d.lens_profile.is_none()
        && !d.lens_extras.has_ready()
    {
        same_image(actual, uncorrected, bytes);
        return bytes;
    }

    let plain = scratch.0.join("plain.linear");
    decode_to(&plain, false);
    same_image(&plain, uncorrected, bytes);
    fs::remove_file(&plain).unwrap();

    let expected = scratch.0.join("calibrated.linear");
    let out = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&expected)
        .unwrap();
    out.set_len(bytes).unwrap();
    let sink = crate::develop::CameraRgbSink::new(&d, &expected).unwrap();
    let region = sink.region(&d);
    let pool = rayon::ThreadPoolBuilder::new()
        .num_threads(2)
        .build()
        .unwrap();
    // Deliberately use different strip boundaries from the streaming decoder.
    for first in (region.y..region.y + region.h).step_by(97) {
        let last = (first + 97).min(region.y + region.h);
        let y = first.saturating_sub(HALO).max(d.active.y);
        let end = (last + HALO).min(d.active.y + d.active.h);
        let normalized = normalized_tile(raw, &d, y, end - y, &cancel).unwrap();
        let image = pool
            .install(|| sink.develop(&d, y, end - y, normalized, &cancel))
            .unwrap();
        sink.emit_strip(&d, &out, &image, y, first, last, &cancel)
            .unwrap();
    }
    pool.install(|| sink.finish(&d, &out, &cancel)).unwrap();
    drop(out);
    same_image(actual, &expected, bytes);
    println!(
        "Both uncorrected and {} exact: {bytes} bytes",
        probe.development_policy
    );
    bytes
}
