//! File mappings are confined to our own preallocated scratch files. Never
//! mmap a public RAW input. In particular, an input truncated during decode
//! must still give an ordinary read error, not a signal.
use super::*;
use std::os::{fd::AsRawFd, unix::fs::MetadataExt};

pub(super) struct Mapping {
    ptr: *mut libc::c_void,
    len: usize,
}

impl Mapping {
    fn new(file: &File, len: usize, write: bool) -> Option<Self> {
        if len == 0 || len > isize::MAX as usize {
            return None;
        }
        let stat = file.metadata().ok()?;
        let private = if write {
            stat.nlink() <= 1 && stat.mode() & 0o077 == 0
        } else {
            stat.nlink() == 0
        };
        if !private
            || !stat.is_file()
            || stat.len() != len as u64
            || stat.blocks().saturating_mul(512) < len as u64
        {
            return None;
        }
        let (access, kind) = if write {
            (libc::PROT_WRITE, libc::MAP_SHARED)
        } else {
            (libc::PROT_READ, libc::MAP_PRIVATE)
        };
        // SAFETY: these are exclusively owned, fixed-size decode spools.
        // The creator holds the file open and never truncates it. For write
        // mappings the destination is created with O_EXCL and remains
        // private until sync_data and a successful return to the caller.
        let ptr =
            unsafe { libc::mmap(std::ptr::null_mut(), len, access, kind, file.as_raw_fd(), 0) };
        if ptr == libc::MAP_FAILED {
            return None;
        }
        let mapping = Self { ptr, len };
        if mapping.ptr.is_null() {
            return None;
        }
        Some(mapping)
    }

    pub(super) fn camera(file: &File, width: usize, height: usize) -> Option<Self> {
        let m = Self::new(file, width.checked_mul(height)?.checked_mul(12)?, false)?;
        // A packed camera-space image is accessed in small warped rectangles.
        // Full sequential readahead here can evict the active tile set.
        unsafe {
            libc::madvise(m.ptr, m.len, libc::MADV_RANDOM);
        }
        Some(m)
    }

    pub(super) fn bytes(&self) -> &[u8] {
        // SAFETY: only camera() exposes a Mapping outside this module.
        // No writer can access the backing until the current stage ends.
        unsafe { std::slice::from_raw_parts(self.ptr.cast(), self.len) }
    }

    pub(super) fn release(&self) {
        if self.len > 8 * 1024 * 1024 {
            // Only on immutable, unlinked camera images between tile rows.
            unsafe {
                libc::madvise(self.ptr, self.len, libc::MADV_DONTNEED);
            }
        }
    }
}

impl Drop for Mapping {
    fn drop(&mut self) {
        // SAFETY: one successful mmap, no references survive this drop.
        unsafe {
            libc::munmap(self.ptr, self.len);
        }
    }
}

// A rotated strip lands in many discontiguous destination rows. Transpose
// cache-sized blocks directly into the reserved output. No per-column
// allocation, staging write or full-frame anonymous allocation. A filesystem
// without preallocation/mapping support falls back to the pwrite path.
#[cfg(target_endian = "little")]
pub(super) fn transpose(
    d: &Development,
    file: &File,
    pixels: &rawler::pixarray::Color2D<f32, 3>,
    tile: Rect,
    region: Rect,
    cancel: &AtomicBool,
) -> Result<bool> {
    let crop = d.crop;
    let Some(size) = crop.w.checked_mul(crop.h).and_then(|v| v.checked_mul(12)) else {
        return Err(err("INVALID_INPUT", "spool"));
    };
    let Some(out) = Mapping::new(file, size, true) else {
        return Ok(false);
    };
    let reverse_x = matches!(d.orientation, 6 | 7);
    let reverse_y = matches!(d.orientation, 7 | 8);
    // Reuse the same destination pages while traversing each group of
    // at most 64 output scanlines. Unmap the strip before the next emit.
    for x0 in (region.x..region.x + region.w).step_by(64) {
        let x1 = (x0 + 64).min(region.x + region.w);
        for y0 in (region.y..region.y + region.h).step_by(16) {
            if cancel.load(Ordering::Relaxed) {
                return Err(err("CANCELLED", "spool"));
            }
            let y1 = (y0 + 16).min(region.y + region.h);
            for x in x0..x1 {
                let row = if reverse_y {
                    crop.w - 1 - (x - crop.x)
                } else {
                    x - crop.x
                };
                let column = if reverse_x {
                    crop.h - (y1 - crop.y)
                } else {
                    y0 - crop.y
                };
                let start = (row * crop.h + column) * 12;
                if start
                    .checked_add((y1 - y0) * 12)
                    .is_none_or(|end| end > size)
                {
                    return Err(err("INVALID_INPUT", "spool"));
                }
                for i in 0..y1 - y0 {
                    let y = if reverse_x { y1 - 1 - i } else { y0 + i };
                    let rgb = &pixels.data[(y - tile.y) * tile.w + x - tile.x];
                    // SAFETY: [f32;3] has exactly 12 initialized bytes. The
                    // checked span is inside this mapping, disjoint from
                    // the source Vec and all other output rectangles.
                    unsafe {
                        std::ptr::copy_nonoverlapping(
                            rgb.as_ptr().cast::<u8>(),
                            out.ptr.cast::<u8>().add(start + i * 12),
                            12,
                        );
                    }
                }
            }
        }
    }
    Ok(true)
}
