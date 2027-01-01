//! A private, fixed-length export spool. The writer owns all unpublished
//! bytes. A reader is only given the frozen prefix by the row barrier.
//! Never map user input or a sparse output for writing.
use std::{fs::File, io, os::fd::AsRawFd, ptr::NonNull};

const RELEASE: usize = 16 * 1024 * 1024;
pub(crate) struct SpoolMap<const WRITE: bool> {
    ptr: NonNull<u8>,
    len: usize,
    released: usize,
}
// No reference to the mapping escapes the owning worker. Only exclusive
// access permits writing or discarding pages.
unsafe impl<const WRITE: bool> Send for SpoolMap<WRITE> {}

impl<const WRITE: bool> SpoolMap<WRITE> {
    /// Caller holds a pinned app-private inode with no concurrent truncate.
    /// Writers must have successfully allocated all backing extents.
    pub(crate) unsafe fn open(file: &File, size: u64) -> Option<Self> {
        if size < RELEASE as u64 || size > isize::MAX as u64 || file.metadata().ok()?.len() != size {
            return None;
        }
        let (prot, flags) = if WRITE {
            (libc::PROT_WRITE | libc::PROT_READ, libc::MAP_SHARED)
        } else {
            (libc::PROT_READ, libc::MAP_PRIVATE)
        };
        let len = size as usize;
        let p = unsafe { libc::mmap(std::ptr::null_mut(), len, prot, flags, file.as_raw_fd(), 0) };
        if p == libc::MAP_FAILED { return None; }
        let Some(ptr) = NonNull::new(p.cast()) else {
            unsafe { libc::munmap(p, len); }
            return None;
        };
        if !WRITE {
            unsafe { libc::madvise(p, len, libc::MADV_SEQUENTIAL); }
        }
        Some(Self { ptr, len, released: 0 })
    }

    /// Only retire entire windows. Never discard the page straddling the
    /// current row, even on 16 KiB Android kernels. MAP_SHARED preserves the
    /// file's dirty page-cache contents until the normal commit fsync.
    pub(crate) fn retire(&mut self, end: u64) {
        let end = end.min(self.len as u64) as usize / RELEASE * RELEASE;
        if end > self.released {
            unsafe {
                libc::madvise(self.ptr.as_ptr().add(self.released).cast(), end - self.released, libc::MADV_DONTNEED);
            }
            self.released = end;
        }
    }
}
impl SpoolMap<true> {
    pub(crate) fn write(&mut self, offset: u64, bytes: &[u8]) -> io::Result<()> {
        let start = usize::try_from(offset).map_err(|_| io::ErrorKind::InvalidInput)?;
        if start < self.released || start.checked_add(bytes.len()).is_none_or(|end| end > self.len) {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        // Only the specified tile row is mutable, never the frozen prefix.
        unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), self.ptr.as_ptr().add(start), bytes.len()); }
        Ok(())
    }
}
impl SpoolMap<false> {
    /// Only completed, immutable rows may be passed in.
    pub(crate) unsafe fn frozen(&self, offset: u64, count: usize) -> &[u8] {
        assert!(offset <= self.len as u64 && count <= self.len - offset as usize);
        unsafe { std::slice::from_raw_parts(self.ptr.as_ptr().add(offset as usize), count) }
    }
}
impl<const WRITE: bool> Drop for SpoolMap<WRITE> {
    fn drop(&mut self) {
        unsafe { libc::munmap(self.ptr.as_ptr().cast(), self.len); }
    }
}
