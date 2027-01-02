//! The cache source is a leased export snapshot. Hash one descriptor and
//! refuse a changed source even when the path, length and millisecond mtime
//! still match. Unlike a mapped external file, a concurrent short read cannot
//! deliver SIGBUS. RustCrypto dispatches to SHA-2 instructions on Android.
use crate::checkpoint::Sha256;
use std::fs::{self, OpenOptions};
use std::os::unix::fs::FileExt;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;

const STEP: usize = 1024 * 1024;
fn version(m: &fs::Metadata) -> Stamp {
    (
        m.dev(),
        m.ino(),
        m.len(),
        m.ctime(),
        m.ctime_nsec(),
        m.mtime(),
        m.mtime_nsec(),
    )
}

// At most one app-owned export snapshot can share its SHA during a queue
// attempt. Pin the actual descriptor to prevent inode reuse. No digest is
// deserialized, supplied by the caller, or shared after the attempt closes.
type Stamp = (u64, u64, u64, i64, i64, i64, i64);
struct Snapshot {
    id: i64,
    path: std::path::PathBuf,
    file: fs::File,
    stamp: Stamp,
    digest: std::sync::OnceLock<String>,
}
static SNAPSHOT: std::sync::Mutex<Option<std::sync::Arc<Snapshot>>> = std::sync::Mutex::new(None);

impl Snapshot {
    // A second queue entry can link this spool and be cancelled before
    // the next lookup. The link count then returns to its original value
    // while ctime changes. Rehash the pinned descriptor on *any* such
    // metadata change, never a freshly opened (possibly replaced) path.
    fn bound_stamp(&self) -> Option<Stamp> {
        let m = version(&self.file.metadata().ok()?);
        let p = fs::symlink_metadata(&self.path).ok()?;
        (p.is_file()
            && version(&p) == m
            && (m.0, m.1, m.2, m.5, m.6)
                == (
                    self.stamp.0,
                    self.stamp.1,
                    self.stamp.2,
                    self.stamp.5,
                    self.stamp.6,
                ))
            .then_some(m)
    }

    fn current(&self) -> bool {
        self.bound_stamp() == Some(self.stamp)
    }

    // The Kotlin cold path asks after render. A warm miss hashes before
    // render. Concurrent independent readers never block one another.
    fn verified(&self, mut active: impl FnMut() -> bool) -> Option<String> {
        if !active() {
            return None;
        }
        if let Some(value) = self.digest.get() {
            if self.current() {
                if !active() {
                    return None;
                }
                if self.current() {
                    return Some(value.clone());
                }
            }
        }
        // Adding and cancelling one queue entry can straddle two full
        // reads. Retry once per link transition, but require a completely
        // stable pass, including ctime, before trusting any digest. Bound
        // the work if the source keeps changing.
        for _ in 0..3 {
            let before = self.bound_stamp()?;
            let value = hash_descriptor(&self.file, before.2, &mut active)?;
            if !active() {
                return None;
            }
            if self.bound_stamp()? == before {
                let stored = self.digest.get_or_init(|| value.clone());
                return (stored == &value).then_some(value);
            }
        }
        None
    }
}

pub(super) fn begin(path: &Path, bytes: u64) -> Option<i64> {
    use std::sync::atomic::{AtomicI64, Ordering};
    static NEXT: AtomicI64 = AtomicI64::new(1);
    if bytes < 8 * 1024 * 1024 || !path.is_absolute() || fs::canonicalize(path).ok()? != path {
        return None;
    }
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .ok()?;
    let meta = file.metadata().ok()?;
    if !meta.is_file()
        || meta.len() != bytes
        || meta.ino() == 0
        || meta.ctime_nsec() % 1_000_000 == 0
    {
        return None;
    }
    let id = NEXT.fetch_add(1, Ordering::Relaxed);
    let snapshot = Snapshot {
        id,
        path: path.into(),
        file,
        stamp: version(&meta),
        digest: Default::default(),
    };
    if !snapshot.current() {
        return None;
    }
    let mut slot = SNAPSHOT.lock().ok()?;
    if slot.is_some() {
        return None;
    }
    *slot = Some(std::sync::Arc::new(snapshot));
    Some(id)
}

pub(super) fn end(id: i64) {
    if let Ok(mut slot) = SNAPSHOT.lock() {
        if slot.as_ref().is_some_and(|s| s.id == id) {
            *slot = None;
        }
    }
}

fn snapshot(path: &Path, bytes: u64) -> Option<std::sync::Arc<Snapshot>> {
    let owner = SNAPSHOT.lock().ok()?.clone()?;
    (owner.path == path && owner.stamp.2 == bytes).then_some(owner)
}

pub(super) fn checkpoint_digest(
    path: &Path,
    bytes: u64,
    cancelled: &mut impl FnMut() -> bool,
) -> Option<std::io::Result<String>> {
    let owner = snapshot(path, bytes)?;
    let mut interrupted = false;
    let digest = owner.verified(|| {
        interrupted = cancelled();
        !interrupted
    });
    Some(digest.ok_or_else(|| {
        if interrupted {
            std::io::ErrorKind::Interrupted
        } else {
            std::io::ErrorKind::InvalidData
        }
        .into()
    }))
}

pub(super) fn digest(path: &Path, bytes: u64, active: impl FnMut() -> bool) -> Option<String> {
    match snapshot(path, bytes) {
        Some(owner) => owner.verified(active),
        None => read_digest(path, bytes, active),
    }
}

fn read_digest(path: &Path, bytes: u64, mut active: impl FnMut() -> bool) -> Option<String> {
    if !active() || bytes == 0 {
        return None;
    }
    let f = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .ok()?;
    let before = f.metadata().ok()?;
    if !before.is_file() || before.len() != bytes {
        return None;
    }
    let value = hash_descriptor(&f, bytes, &mut active)?;
    if !active()
        || version(&before) != version(&f.metadata().ok()?)
        || version(&before) != version(&fs::symlink_metadata(path).ok()?)
    {
        return None;
    }
    Some(value)
}

fn hash_descriptor(f: &fs::File, bytes: u64, active: &mut impl FnMut() -> bool) -> Option<String> {
    let mut hash = Sha256::new();
    let mut buf = vec![0; bytes.min(STEP as u64) as usize];
    let mut remaining = bytes;
    while remaining != 0 {
        if !active() {
            return None;
        }
        let n = remaining.min(buf.len() as u64) as usize;
        f.read_exact_at(&mut buf[..n], bytes - remaining).ok()?;
        hash.update(&buf[..n]);
        remaining -= n as u64;
    }
    Some(hash.finish())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn attempt_shares_only_verified_content_and_restarts_with_a_fresh_hash() {
        let root = std::env::temp_dir().join(format!("scope-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let path = root.canonicalize().unwrap().join("input.rgb");
        let size = 12 * 1024 * 1024;
        let create = || {
            let file = fs::File::create(&path).unwrap();
            file.set_len(size).unwrap();
            for _ in 0..32 {
                file.write_all_at(b"abc", size - 3).unwrap();
                if file.metadata().unwrap().ctime_nsec() % 1_000_000 != 0 {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(1));
            }
        };
        create();
        let alias = root.join("alias");
        std::os::unix::fs::symlink(&path, &alias).unwrap();
        assert!(begin(&alias, size).is_none());
        assert!(begin(&path, size + 1).is_none());
        let id = begin(&path, size).unwrap();
        assert!(begin(&path, size).is_none());
        let cancel = checkpoint_digest(&path, size, &mut || true)
            .unwrap()
            .unwrap_err();
        assert_eq!(cancel.kind(), std::io::ErrorKind::Interrupted);
        let mut calls = 0;
        let expected = checkpoint_digest(&path, size, &mut || {
            calls += 1;
            false
        })
        .unwrap()
        .unwrap();
        assert!(calls > 12);
        calls = 0;
        assert_eq!(
            digest(&path, size, || {
                calls += 1;
                true
            }),
            Some(expected.clone())
        );
        assert_eq!(calls, 2);
        assert!(digest(&path, size, || false).is_none());
        let linked = root.join("intake");
        for warm in [false, true] {
            // A second queued export creates a link, then gets cancelled.
            // Check both an outstanding link and a return to the old count.
            std::thread::sleep(std::time::Duration::from_millis(2));
            fs::hard_link(&path, &linked).unwrap();
            if warm {
                assert_eq!(
                    checkpoint_digest(&path, size, &mut || false)
                        .unwrap()
                        .unwrap(),
                    expected
                );
            }
            fs::remove_file(&linked).unwrap();
            calls = 0;
            let actual = checkpoint_digest(&path, size, &mut || {
                calls += 1;
                false
            })
            .unwrap()
            .unwrap();
            assert_eq!(actual, expected);
            assert!(calls > 12, "ctime change requires a full read");
        }
        calls = 0;
        let error = checkpoint_digest(&path, size, &mut || {
            calls += 1;
            calls == 4
        })
        .unwrap()
        .unwrap_err();
        assert_eq!(error.kind(), std::io::ErrorKind::Interrupted);
        let old = fs::metadata(&path).unwrap().modified().unwrap();
        let writer = OpenOptions::new().write(true).open(&path).unwrap();
        std::thread::sleep(std::time::Duration::from_millis(2));
        writer.write_all_at(b"def", size - 3).unwrap();
        writer.set_modified(old).unwrap();
        assert!(digest(&path, size, || true).is_none());
        assert!(
            checkpoint_digest(&path, size, &mut || false)
                .unwrap()
                .is_err()
        );
        end(id);
        assert_ne!(digest(&path, size, || true), Some(expected.clone()));
        create();
        let retry = begin(&path, size).unwrap();
        end(id);
        calls = 0;
        assert_eq!(
            digest(&path, size, || {
                calls += 1;
                true
            }),
            Some(expected.clone())
        );
        assert!(calls > 12);
        calls = 0;
        assert_eq!(
            checkpoint_digest(&path, size, &mut || {
                calls += 1;
                false
            })
            .unwrap()
            .unwrap(),
            expected
        );
        assert_eq!(calls, 2);
        fs::rename(&path, root.join("other")).unwrap();
        create();
        assert!(
            checkpoint_digest(&path, size, &mut || false)
                .unwrap()
                .is_err()
        );
        end(retry);
        assert!(checkpoint_digest(&path, size, &mut || false).is_none());
        // Cold attempt without a cached digest, with a relink during hashing.
        let cold = begin(&path, size).unwrap();
        calls = 0;
        let actual = checkpoint_digest(&path, size, &mut || {
            calls += 1;
            if calls == 4 {
                std::thread::sleep(std::time::Duration::from_millis(2));
                fs::hard_link(&path, &linked).unwrap();
            }
            if calls == 17 {
                std::thread::sleep(std::time::Duration::from_millis(2));
                fs::remove_file(&linked).unwrap();
            }
            false
        })
        .unwrap()
        .unwrap();
        assert_eq!(actual, expected);
        assert!(calls > 36);
        end(cold);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn matches_sha_and_rejects_alias_cancel_resize_and_replacement() {
        let root = std::env::temp_dir().join(format!("encoded-hash-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let p = root.join("rgb");
        fs::write(&p, b"abc").unwrap();
        assert_eq!(
            digest(&p, 3, || true).unwrap(),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(digest(&p, 4, || true), None);
        let alias = root.join("alias");
        std::os::unix::fs::symlink(&p, &alias).unwrap();
        assert_eq!(digest(&alias, 3, || true), None);
        for mode in 0..3 {
            let count = STEP + 37;
            fs::write(&p, vec![42; count]).unwrap();
            let mut calls = 0;
            assert_eq!(
                digest(&p, count as u64, || {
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
                }),
                None
            );
        }
        fs::remove_dir_all(root).unwrap();
    }
}
