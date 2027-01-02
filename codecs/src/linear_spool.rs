//! Bounded read-only windows for app-owned, completed linear RGB spools.
//! No path or content provider reaches this layer. The application's owner
//! keeps the file immutable until all synchronous map users have returned.
use std::{
    fs::File,
    os::{
        fd::{AsRawFd, FromRawFd, RawFd},
        unix::fs::FileExt,
    },
};

pub(super) struct Spool {
    file: File,
    len: u64,
    page: usize,
}

pub(super) enum Band {
    Copied(Vec<i8>),
    Mapped {
        address: *mut libc::c_void,
        span: usize,
        skip: usize,
    },
}

impl Drop for Band {
    fn drop(&mut self) {
        if let Band::Mapped { address, span, .. } = self {
            // SAFETY: this object uniquely owns a successful mmap of this length.
            unsafe {
                libc::munmap(*address, *span);
            }
        }
    }
}

impl Band {
    pub(super) fn bytes(&self) -> &[i8] {
        match self {
            Self::Copied(v) => v,
            Self::Mapped {
                address,
                span,
                skip,
            } => {
                // SAFETY: the exact window was bounded against immutable file
                // length before mmap, and the slice borrows its mapping owner.
                unsafe {
                    std::slice::from_raw_parts(address.cast::<i8>().add(*skip), *span - *skip)
                }
            }
        }
    }

    pub(super) fn samples(&self) -> std::borrow::Cow<'_, [f32]> {
        let bytes = self.bytes();
        // SAFETY: every f32 bit pattern is valid and align_to checks alignment.
        let (prefix, pixels, suffix) = unsafe { bytes.align_to::<f32>() };
        if cfg!(target_endian = "little") && prefix.is_empty() && suffix.is_empty() {
            return std::borrow::Cow::Borrowed(pixels);
        }
        std::borrow::Cow::Owned(
            bytes
                .chunks_exact(4)
                .map(|b| f32::from_le_bytes([b[0] as u8, b[1] as u8, b[2] as u8, b[3] as u8]))
                .collect(),
        )
    }
}

impl Spool {
    pub(super) fn open(fd: RawFd, len: u64) -> Option<Self> {
        if fd < 0 || len == 0 {
            return None;
        }
        // SAFETY: duplicate the caller's live descriptor, never take ownership of it.
        let owned = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 0) };
        if owned < 0 {
            return None;
        }
        // SAFETY: fcntl created an owned descriptor.
        let file = unsafe { File::from_raw_fd(owned) };
        let meta = file.metadata().ok()?;
        // SAFETY: this fcntl selector has no pointer argument.
        let flags = unsafe { libc::fcntl(owned, libc::F_GETFL) };
        if flags < 0
            || flags & libc::O_ACCMODE != libc::O_RDONLY
            || !meta.is_file()
            || meta.len() != len
        {
            return None;
        }
        // SAFETY: sysconf takes only a constant selector.
        let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
        if !(1..=65536).contains(&page) || page % 4 != 0 {
            return None;
        }
        Some(Self {
            file,
            len,
            page: page as usize,
        })
    }

    pub(super) fn band(&self, offset: u64, bytes: usize) -> Option<Band> {
        if bytes == 0 || bytes > 1024 * 1024 || offset.checked_add(bytes as u64)? > self.len {
            return None;
        }
        let skip = (offset % self.page as u64) as usize;
        let span = bytes + skip;
        // SAFETY: the private spool is read-only and cannot change length
        // during this call. The aligned offset and span were checked above.
        let address = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                span,
                libc::PROT_READ,
                libc::MAP_PRIVATE,
                self.file.as_raw_fd(),
                (offset - skip as u64).try_into().ok()?,
            )
        };
        if address != libc::MAP_FAILED {
            let result = Band::Mapped {
                address,
                span,
                skip,
            };
            if !address.is_null() {
                return Some(result);
            }
        }
        // Mapping can fail under address-space pressure. A positioned read
        // leaves the shared descriptor cursor unchanged and uses the same cap.
        let mut data = vec![0i8; bytes];
        // SAFETY: u8/i8 have the same size, alignment, and valid bit patterns.
        let dest = unsafe { std::slice::from_raw_parts_mut(data.as_mut_ptr().cast::<u8>(), bytes) };
        self.file.read_exact_at(dest, offset).ok()?;
        Some(Band::Copied(data))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    #[test]
    fn private_read_only_exact_length_and_unaligned_offsets() {
        let path = std::env::temp_dir().join(format!("film-private-spool-{}", std::process::id()));
        let mut writer = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .unwrap();
        writer.write_all(&[17; 10008]).unwrap();
        assert!(Spool::open(writer.as_raw_fd(), 10008).is_none());
        drop(writer);
        let read = File::open(&path).unwrap();
        std::fs::remove_file(path).unwrap();
        assert!(Spool::open(read.as_raw_fd(), 10007).is_none());
        let spool = Spool::open(read.as_raw_fd(), 10008).unwrap();
        drop(read);
        assert_eq!(spool.band(6300, 3708).unwrap().bytes(), &[17; 3708]);
        assert!(spool.band(6300, 3709).is_none());
        assert!(spool.band(u64::MAX, 1).is_none());
    }
}
