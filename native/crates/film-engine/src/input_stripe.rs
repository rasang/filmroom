//! The caller keeps Android's sRGB region decoder, unpremultiplied ARGB
//! pixels, and the exact transfer table used by the existing spool. Only
//! orientation, white compositing and packing of those pixels move here.
use jni::{
    objects::{JClass, JFloatArray, JIntArray, JObject, JValue},
    sys::{jint, jlong}, JNIEnv,
};
use std::{panic::{catch_unwind, AssertUnwindSafe}, time::Instant};

const PIXEL_CAP: usize = 4 * 1024 * 1024;

#[inline]
fn rgb(argb: u32, lut: &[f32; 256]) -> [f32; 3] {
    let alpha = argb >> 24;
    let linear = |v: u32| {
        let byte = v & 255;
        let code = if alpha == 255 { byte } else {
            (byte * alpha + 255 * (255 - alpha) + 127) / 255
        };
        lut[code as usize]
    };
    [linear(argb >> 16), linear(argb >> 8), linear(argb)]
}

// The decoded rectangle is the EXIF inverse of a full-width *display*
// band. Subtracting the rectangle's origin makes its transform local.
fn pack(src: &[i32], width: usize, rows: usize, orientation: i32,
        first: usize, dst: &mut [f32], lut: &[f32; 256]) {
    use rayon::prelude::*;
    let pack_row = |(row, line): (usize, &mut [f32])| {
        let y = first + row;
        let raw = match orientation {
            1 | 2 => y * width,
            3 | 4 => (rows - 1 - y) * width,
            5 | 6 => y,
            7 | 8 => rows - 1 - y,
            _ => unreachable!(),
        };
        let step = if orientation < 5 { 1 } else { rows };
        let backwards = matches!(orientation, 2 | 3 | 6 | 7);
        for (x, out) in line.chunks_exact_mut(3).enumerate() {
            let index = raw + (if backwards { width - 1 - x } else { x }) * step;
            out.copy_from_slice(&rgb(src[index] as u32, lut));
        }
    };
    if dst.len() >= 65_536 {
        dst.par_chunks_exact_mut(width * 3).enumerate().for_each(pack_row);
    } else {
        dst.chunks_exact_mut(width * 3).enumerate().for_each(pack_row);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_filmroom_io_OriginalSpool_nativeStripe(
    mut env: JNIEnv<'_>, _class: JClass<'_>, pixels: JIntArray<'_>,
    width: jint, rows: jint, orientation: jint, stream: JObject<'_>,
    job: JObject<'_>, table: JFloatArray<'_>,
) -> jlong {
    let result = catch_unwind(AssertUnwindSafe(|| -> jni::errors::Result<jlong> {
        // -1 permits the caller to use the original implementation only
        // before this call has touched the output stream.
        if !(1..=40_000).contains(&width) || !(1..=40_000).contains(&rows)
            || !(1..=8).contains(&orientation) || job.is_null() || stream.is_null()
            || pixels.is_null() || table.is_null() { return Ok(-1); }
        let (w, h) = (width as usize, rows as usize);
        let count = w * h;
        if count > PIXEL_CAP || count > env.get_array_length(&pixels)? as usize
            || env.get_array_length(&table)? != 256 { return Ok(-1); }
        let mut lut = [0f32; 256];
        env.get_float_array_region(&table, 0, &mut lut)?;
        let mut src = Vec::new();
        if src.try_reserve_exact(count).is_err() { return Ok(-1); }
        src.resize(count, 0i32);
        env.get_int_array_region(&pixels, 0, &mut src)?;
        let batch = ((512 * 1024) / (12 * w)).clamp(1, 64).min(h);
        let mut output = vec![0f32; batch * w * 3];
        let bytes = env.new_byte_array((output.len()*4) as i32)?;
        let checks = env.find_class("kotlinx/coroutines/JobKt")?;
        let mut write_ns = 0;
        for first in (0..h).step_by(batch) {
            env.call_static_method(&checks, "ensureActive",
                "(Lkotlin/coroutines/CoroutineContext;)V", &[JValue::Object(&job)])?;
            let part = &mut output[..batch.min(h-first) * w * 3];
            pack(&src, w, h, orientation, first, part, &lut);
            #[cfg(target_endian="big")]
            for v in part.iter_mut() { *v = f32::from_bits(v.to_bits().swap_bytes()); }
            let start = Instant::now();
            env.set_byte_array_region(&bytes, 0, bytemuck::cast_slice(part))?;
            env.call_method(&stream, "write", "([BII)V", &[
                JValue::Object(&bytes), JValue::Int(0), JValue::Int((part.len()*4) as i32)
            ])?;
            write_ns += start.elapsed().as_nanos() as i64;
        }
        Ok(write_ns)
    }));
    if let Ok(Ok(ns)) = result { return ns; }
    // Preserve coroutine cancellation or the original Java write exception.
    // Never restart a partially written strip on an exception.
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/io/IOException", "Could not prepare linear export pixels");
    }
    -2
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn all_exif_bands_match_full_source_with_alpha() {
        let lut = std::array::from_fn(|x| (x as f32 / 255.).powf(2.2));
        for o in 1..=8 {
            let (w,h) = (37usize, 29usize);
            let (rw,rh) = if o < 5 {(w,h)} else {(h,w)};
            let sample = |x:usize,y:usize| ((y*rw+x) as i32).wrapping_mul(0x675be1c3);
            let coords = |x:usize, y:usize| {
                let a = match o {1|4=>x, 2|3=>rw-1-x, 5|6=>y, _=>rw-1-y};
                let b = match o {1|2=>y, 3|4=>rh-1-y, 5|8=>x, _=>rh-1-x};
                (a,b)
            };
            for top in (0..h).step_by(8) {
                let rows = 8.min(h-top);
                let (x0,y0)=coords(0,top);
                let (x1,y1)=coords(w-1,top+rows-1);
                let mut rect=Vec::new();
                for y in y0.min(y1)..=y0.max(y1) {
                    for x in x0.min(x1)..=x0.max(x1) { rect.push(sample(x,y)); }
                }
                let mut out=vec![0.;w*rows*3];
                for (i,piece) in out.chunks_mut(3*w*3).enumerate() {
                    pack(&rect,w,rows,o,3*i,piece,&lut);
                }
                for (i,pixel) in out.chunks_exact(3).enumerate() {
                    let (x,y)=coords(i%w,top+i/w);
                    let [a,r,g,b]=sample(x,y).to_be_bytes();
                    let white=|v:u8| lut[255-(((255-v) as usize*a as usize+127)/255)];
                    assert_eq!(pixel,[white(r),white(g),white(b)]);
                }
            }
        }
    }
}
