//! Gain map accumulation for UltraHdrJpeg. Partition by *destination* cell to
//! keep the source y,x reduction in exactly the same order on any worker count.
//! The caller owns the source file streams, cancellation and display metadata.
use super::linear_spool::{Band, Spool};
use jni::{
    JNIEnv,
    objects::{JBooleanArray, JByteArray, JClass, JFloatArray},
    sys::jboolean,
};
use rayon::prelude::*;

const MAX_BYTES: usize = 512 * 1024;
const KNEE: f32 = 0.60;
const HALF: f32 = 0.05;

fn highlight_gain(level: f32) -> f32 {
    let x = level.min(1.);
    if x <= KNEE - HALF {
        return 1.;
    }
    let above = x - KNEE;
    let shoulder = if above >= HALF {
        above
    } else {
        let rise = above + HALF;
        rise * rise / (4. * HALF)
    };
    1. + (2.3 - 1.) * shoulder / level
}

fn index(i: usize, size: usize, map: usize) -> usize {
    (2 * i + 1) * map / (2 * size)
}

// First source pixel whose center maps to cell i (ceil(i * size/map - .5)).
fn start(i: usize, size: usize, map: usize) -> usize {
    (2 * i * size + map - 1) / (2 * map)
}

struct Gain {
    weights: [f32; 3],
    clip: f32,
    white: f32,
    inverse_white: f32,
    restore: bool,
}

fn rgb(bytes: &[i8]) -> [f32; 3] {
    std::array::from_fn(|c| {
        let v = &bytes[c * 4..];
        f32::from_le_bytes([v[0] as u8, v[1] as u8, v[2] as u8, v[3] as u8])
    })
}

impl Gain {
    fn add(&self, cell: &mut [f32; 4], base: [f32; 3], extended: Option<[f32; 3]>) -> bool {
        let [ry, gy, by] = self.weights;
        let [r, g, b] = base.map(|c| c.clamp(0., self.clip));
        let y = ry * r + gy * g + by * b;
        let hdr = if extended.is_none() && base == [r, g, b] {
            y
        } else {
            // Preserve NaN for the finite check. f32::max would discard it.
            let [hr, hg, hb] = extended
                .unwrap_or(base)
                .map(|c| if c < 0. { 0. } else { c });
            ry * hr + gy * hg + by * hb
        };
        if !y.is_finite() || !hdr.is_finite() {
            return false;
        }
        let peak = r.max(g).max(b);
        cell[0] += y;
        cell[3] = cell[3].max(peak);
        let recovered = if self.restore {
            y + (hdr - y.max(self.white)).max(0.)
        } else {
            hdr
        };
        let value = y * self.inverse_white;
        let channel = peak * self.inverse_white;
        if recovered == y && channel <= KNEE - HALF && value <= KNEE - HALF {
            cell[1] += y;
        } else {
            let target = y * highlight_gain(value);
            let bounded = recovered.max(target).min(4. * y);
            cell[1] += bounded;
            let color = if peak == y {
                target
            } else {
                y * highlight_gain(channel)
            };
            cell[2] += (color - bounded).max(0.);
        }
        true
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_filmroom_codec_NativeCodecBridge_nativeGainRows(
    env: JNIEnv,
    _: JClass,
    base: JByteArray,
    extended: JByteArray,
    base_fd: i32,
    extended_fd: i32,
    width: i32,
    height: i32,
    map_width: i32,
    map_height: i32,
    row: i32,
    rows: i32,
    weights: JFloatArray,
    clip: f32,
    white: f32,
    restore: jboolean,
    mask: JBooleanArray,
    sdr: JFloatArray,
    hdr: JFloatArray,
    color: JFloatArray,
    peak: JFloatArray,
) -> jboolean {
    let run = || -> Option<()> {
        if !(1..=30000).contains(&width)
            || !(1..=30000).contains(&height)
            || !(1..=width.min(1536)).contains(&map_width)
            || !(1..=height.min(1536)).contains(&map_height)
            || !(0..height).contains(&row)
            || !(1..=(height - row).min(64)).contains(&rows)
            || !(clip > 0. && clip <= 1. && white > 0. && white <= 1.)
            || env.get_array_length(&weights).ok()? != 3
        {
            return None;
        }
        let cells = map_width * map_height;
        let planes = [&sdr, &hdr, &color, &peak];
        if cells > 1048576
            || planes
                .iter()
                .any(|a| env.get_array_length(*a).ok() != Some(cells))
            || (!mask.is_null() && env.get_array_length(&mask).ok()? != cells)
        {
            return None;
        }
        let mut params = Gain {
            weights: [0.; 3],
            clip,
            white,
            inverse_white: 1. / white,
            restore: restore != 0,
        };
        env.get_float_array_region(&weights, 0, &mut params.weights)
            .ok()?;
        if !params.weights.iter().all(|w| w.is_finite() && *w > 0.) {
            return None;
        }
        let (w, h, mw, mh) = (
            width as usize,
            height as usize,
            map_width as usize,
            map_height as usize,
        );
        let (top, bottom) = (row as usize, (row + rows) as usize);
        let (first, last) = (index(top, h, mh), index(bottom - 1, h, mh));
        let count = (last - first + 1) * mw;
        let offset = (mw * first) as i32;
        let n = w * (bottom - top) * 12;
        if n > MAX_BYTES {
            return None;
        }
        let read = |array: &JByteArray, fd: i32| -> Option<Band> {
            if fd >= 0 {
                return Spool::open(fd, w as u64 * h as u64 * 12)?
                    .band(top as u64 * w as u64 * 12, n);
            }
            if array.is_null() || env.get_array_length(array).ok()? < n as i32 {
                return None;
            }
            let mut bytes = vec![0; n];
            env.get_byte_array_region(array, 0, &mut bytes).ok()?;
            Some(Band::Copied(bytes))
        };
        let raw_band = read(&base, base_fd)?;
        let hdr_band = if extended.is_null() && extended_fd < 0 {
            None
        } else {
            Some(read(&extended, extended_fd)?)
        };
        let raw = raw_band.bytes();
        let other = hdr_band.as_ref().map(Band::bytes);
        let mut enabled = vec![1; count];
        if !mask.is_null() {
            env.get_boolean_array_region(&mask, offset, &mut enabled)
                .ok()?;
        }
        let mut values = vec![[0.; 4]; count];
        let mut scratch = vec![0.; count];
        // Only the first row can contain a partially accumulated cell.
        if top > start(first, h, mh) {
            for (k, plane) in planes.iter().enumerate() {
                env.get_float_array_region(plane, offset, &mut scratch[..mw])
                    .ok()?;
                for (cell, &x) in values[..mw].iter_mut().zip(&scratch) {
                    cell[k] = x;
                }
            }
        }
        let accumulate = |(i, cell): (usize, &mut [f32; 4])| {
            if enabled[i] == 0 {
                return true;
            }
            let (x, y) = (i % mw, first + i / mw);
            let (left, right) = (start(x, w, mw), start(x + 1, w, mw));
            for sy in top.max(start(y, h, mh))..bottom.min(start(y + 1, h, mh)) {
                let row_at = (sy - top) * w;
                for at in row_at + left..row_at + right {
                    let base = rgb(&raw[12 * at..]);
                    let hdr = other.as_ref().map(|o| rgb(&o[12 * at..]));
                    if !params.add(cell, base, hdr) {
                        return false;
                    }
                }
            }
            true
        };
        let ok = match super::parallel::shared_pool() {
            Some((pool, _)) if n >= 128 * 1024 => {
                pool.install(|| values.par_iter_mut().enumerate().all(accumulate))
            }
            _ => values.iter_mut().enumerate().all(accumulate),
        };
        if !ok {
            return None;
        }
        for (k, plane) in planes.iter().enumerate() {
            for (x, cell) in scratch.iter_mut().zip(&values) {
                *x = cell[k];
            }
            env.set_float_array_region(plane, offset, &scratch).ok()?;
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
    fn cell_bounds_inverse_all_source_centers_including_half_pixel_ties() {
        for (size, map) in [
            (1, 1),
            (30000, 1536),
            (8144, 1180),
            (6128, 888),
            (311, 128),
            (1024, 1024),
            (13, 1),
        ] {
            for i in 0..size {
                let j = index(i, size, map);
                assert!((start(j, size, map)..start(j + 1, size, map)).contains(&i));
            }
        }
    }
    #[test]
    fn nan_is_not_silently_clipped() {
        let gain = Gain {
            weights: [0.25, 0.5, 0.25],
            clip: 1.,
            white: 1.,
            inverse_white: 1.,
            restore: false,
        };
        assert!(!gain.add(&mut [0.; 4], [0.; 3], Some([f32::NAN; 3])));
        assert!(!gain.add(&mut [0.; 4], [f32::NAN; 3], None));
        let mut c = [0.; 4];
        assert!(gain.add(&mut c, [3.; 3], None));
        assert_eq!(c, [1., 3., 0., 1.]);
    }
}
