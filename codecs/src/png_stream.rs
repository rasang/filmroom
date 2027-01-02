//! Overlap exact RGB8 conversion of the next block with platform zlib
//! compression of its predecessor. Only the JNI caller touches Java streams.
//! IDAT, metadata, optional cache writes and progress remain Kotlin-owned.
use super::linear_spool::Spool;
use super::png_rows::{BUCKETS, convert, lengths};
use jni::{
    JNIEnv,
    objects::{JByteArray, JClass, JFloatArray, JObject, JValue},
    sys::jboolean,
};
use std::{ffi::c_void, ptr::NonNull};

unsafe extern "C" {
    fn film_png_open() -> *mut c_void;
    fn film_png_block(
        z: *mut c_void,
        data: *const i8,
        count: u32,
        output: *mut i8,
        capacity: u32,
        last: i32,
    ) -> i32;
    fn film_png_close(z: *mut c_void);
}

struct Stream(NonNull<c_void>);
// SAFETY: the stream uses zlib's default allocation functions, has a stable
// address, and is exclusively borrowed for each synchronous block operation.
// No thread-affine resources or outstanding source/destination buffers.
unsafe impl Send for Stream {}
impl Stream {
    fn open() -> Option<Self> {
        // SAFETY: wrapper initializes its own z_stream or returns null.
        NonNull::new(unsafe { film_png_open() }).map(Self)
    }
    fn push(&mut self, data: &[i8], output: &mut [i8], last: bool) -> Option<usize> {
        // SAFETY: exclusive stream, live non-overlapping slices. All sizes are
        // checked before the C call and the wrapper clears its buffer pointers.
        let written = unsafe {
            film_png_block(
                self.0.as_ptr(),
                data.as_ptr(),
                data.len().try_into().ok()?,
                output.as_mut_ptr(),
                output.len().try_into().ok()?,
                last as i32,
            )
        };
        usize::try_from(written).ok().filter(|&n| n <= output.len())
    }
}
impl Drop for Stream {
    fn drop(&mut self) {
        // SAFETY: allocated by film_png_open, uniquely owned even on cancellation.
        unsafe { film_png_close(self.0.as_ptr()) }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_filmroom_codec_NativeCodecBridge_nativePngEncode(
    mut env: JNIEnv,
    _: JClass,
    width: i32,
    height: i32,
    cuts: JFloatArray,
    first: JByteArray,
    io: JObject,
    fd: i32,
) -> jboolean {
    let run = || -> Option<()> {
        if !(1..=16384).contains(&width)
            || !(1..=30000).contains(&height)
            || env.get_array_length(&cuts).ok()? != 257
            || env.get_array_length(&first).ok()? != BUCKETS as i32
            || io.is_null()
        {
            return None;
        }
        let (w, h) = (width as usize, height as usize);
        let batch = (1024 * 1024 / (w * 12)).min(32).min(h);
        let (raw, coded) = lengths(w, batch)?;
        let mut thresholds = [0f32; 257];
        let mut hints = [0i8; BUCKETS];
        env.get_float_array_region(&cuts, 0, &mut thresholds).ok()?;
        env.get_byte_array_region(&first, 0, &mut hints).ok()?;
        let mut z = Stream::open()?;
        let spool = if fd >= 0 {
            Some(Spool::open(fd, w as u64 * h as u64 * 12)?)
        } else {
            None
        };
        let mut source = vec![0; if spool.is_some() { 0 } else { raw }];
        let mut next = vec![0; coded];
        let mut previous = vec![0; coded];
        // Covers a full block, incompressible expansion, zlib's default
        // pending output buffer and all lookahead, without an extra flush.
        let mut output = vec![0; coded + 128 * 1024];
        let exchange = env
            .new_byte_array(source.len().max(output.len()) as i32)
            .ok()?;
        let mut queued = 0;
        for y in (0..h).step_by(batch).chain(std::iter::once(h)) {
            let last = y == h;
            let rows = batch.min(h - y);
            let n = rows * w * 12;
            let m = rows * (w * 3 + 1);
            let mapped = if last {
                None
            } else if let Some(ref file) = spool {
                Some(file.band(y as u64 * w as u64 * 12, n)?)
            } else {
                env.call_method(
                    &io,
                    "readRows",
                    "([BI)V",
                    &[JValue::Object(&exchange), JValue::Int(n as i32)],
                )
                .ok()?;
                env.get_byte_array_region(&exchange, 0, &mut source[..n])
                    .ok()?;
                None
            };
            let bytes = mapped.as_ref().map_or_else(|| &source[..n], |v| v.bytes());
            let mut transfer =
                || last || convert(bytes, w, rows, &thresholds, &hints, &mut next[..m]);
            let mut compress = || {
                if queued == 0 {
                    Some(0)
                } else {
                    z.push(&previous[..queued], &mut output, last)
                }
            };
            let (valid, written) = match super::parallel::shared_pool() {
                Some((pool, _)) if queued > 0 && !last => {
                    pool.install(|| rayon::join(transfer, compress))
                }
                _ => (transfer(), compress()),
            };
            if !valid {
                return None;
            }
            let size = written?;
            if queued > 0 {
                if size > 0 {
                    env.set_byte_array_region(&exchange, 0, &output[..size])
                        .ok()?;
                }
                env.call_method(
                    &io,
                    "compressedRows",
                    "([BII)V",
                    &[
                        JValue::Object(&exchange),
                        JValue::Int(size as i32),
                        JValue::Int(y as i32),
                    ],
                )
                .ok()?;
            }
            std::mem::swap(&mut next, &mut previous);
            queued = m;
        }
        Some(())
    };
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(run))
        .ok()
        .flatten()
        .is_some() as jboolean
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn multiple_blocks_form_one_zlib_stream_with_incompressible_tail() {
        unsafe extern "C" {
            fn uncompress(
                out: *mut u8,
                size: *mut libc::c_ulong,
                data: *const i8,
                count: libc::c_ulong,
            ) -> i32;
        }
        let mut seed = 12345u32;
        let raw: Vec<_> = (0..(1024 * 1024 + 11))
            .map(|_| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                (seed >> 24) as i8
            })
            .collect();
        let mut z = Stream::open().unwrap();
        let mut packed = vec![];
        let mut block = vec![0; 256 * 1024 + 128 * 1024];
        for (i, bytes) in raw.chunks(256 * 1024).enumerate() {
            let n = z.push(bytes, &mut block, i == 4).unwrap();
            packed.extend_from_slice(&block[..n]);
        }
        let mut out = vec![0u8; raw.len()];
        let mut n = out.len() as libc::c_ulong;
        // SAFETY: output is writable, length initialized to capacity and input lengths exact.
        assert_eq!(
            unsafe { uncompress(out.as_mut_ptr(), &mut n, packed.as_ptr(), packed.len() as _) },
            0
        );
        assert_eq!(n as usize, raw.len());
        assert!(raw.iter().zip(out).all(|(&a, b)| a as u8 == b));
    }
}
