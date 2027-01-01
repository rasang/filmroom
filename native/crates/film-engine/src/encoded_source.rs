//! The cache source is a leased export snapshot. Hash one descriptor and
//! refuse a changed source even when the path, length and millisecond mtime
//! still match. Unlike a mapped external file, a concurrent short read cannot
//! deliver SIGBUS. RustCrypto dispatches to SHA-2 instructions on Android.
use crate::checkpoint::Sha256;
use std::fs::{self, OpenOptions};
use std::io::Read;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;

const STEP: usize = 1024 * 1024;
fn version(m: &fs::Metadata) -> (u64, u64, u64, i64, i64, i64, i64) {
    (m.dev(), m.ino(), m.len(), m.ctime(), m.ctime_nsec(), m.mtime(), m.mtime_nsec())
}

pub(super) fn digest(path: &Path, bytes: u64, mut active: impl FnMut() -> bool) -> Option<String> {
    if !active() || bytes == 0 { return None; }
    let mut f = OpenOptions::new().read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path).ok()?;
    let before = f.metadata().ok()?;
    if !before.is_file() || before.len() != bytes { return None; }
    let mut hash = Sha256::new();
    let mut buf = vec![0; bytes.min(STEP as u64) as usize];
    let mut remaining = bytes;
    while remaining != 0 {
        if !active() { return None; }
        let n = remaining.min(buf.len() as u64) as usize;
        f.read_exact(&mut buf[..n]).ok()?;
        hash.update(&buf[..n]);
        remaining -= n as u64;
    }
    if !active() || version(&before) != version(&f.metadata().ok()?)
        || version(&before) != version(&fs::symlink_metadata(path).ok()?) { return None; }
    Some(hash.finish())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_sha_and_rejects_alias_cancel_resize_and_replacement() {
        let root = std::env::temp_dir().join(format!("encoded-hash-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let p = root.join("rgb");
        fs::write(&p, b"abc").unwrap();
        assert_eq!(digest(&p, 3, || true).unwrap(),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assert_eq!(digest(&p, 4, || true), None);
        let alias = root.join("alias");
        std::os::unix::fs::symlink(&p, &alias).unwrap();
        assert_eq!(digest(&alias, 3, || true), None);
        for mode in 0..3 {
            let count = STEP + 37;
            fs::write(&p, vec![42; count]).unwrap();
            let mut calls = 0;
            assert_eq!(digest(&p, count as u64, || {
                calls += 1;
                if calls == 3 {
                    match mode {
                        0 => return false,
                        1 => fs::write(&p, b"").unwrap(),
                        _ => {
                            let other = root.join("other");
                            fs::write(&other, vec![43; count]).unwrap();
                            fs::rename(other, &p).unwrap();
                        }
                    }
                }
                true
            }), None);
        }
        fs::remove_dir_all(root).unwrap();
    }
}
