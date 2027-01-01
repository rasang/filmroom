//! The JPEG quantizer's interval lookup, with the *preview* f64 transfer and rounding.
//! A bucket never interpolates. Near a half-code or transfer break use the old formula.
use std::{sync::OnceLock, time::Instant};
use super::Bands;

const SHIFT: u32 = 12;
const FIRST: u32 = (127 - 16) << (23 - SHIFT);
const END: u32 = 127 << (23 - SHIFT);
const KNEE: f64 = 0.0031308;
const SLOW: u8 = 0; // True black is cheap on the linear branch, too.

#[inline]
fn transfer(v: f32) -> f64 {
    let x = (v as f64).clamp(0.0, 1.0);
    let s = if x <= KNEE { x * 12.92 } else { 1.055 * x.powf(1.0 / 2.4) - 0.055 };
    s * 255.0
}

fn build_tables() -> (Box<[u8]>, [f32; 255]) {
    let edge = |key: u32| f32::from_bits(key << SHIFT);
    let mut low = transfer(edge(FIRST));
    let table = (FIRST..END).map(|key| {
        let high = transfer(edge(key + 1));
        let code = (low + 0.5).floor();
        // Both branches are monotone separately. Include the next bucket's
        // endpoint and a further 0.001 code guard for libm rounding differences.
        let crosses_knee = edge(key) as f64 <= KNEE && edge(key + 1) as f64 > KNEE;
        let inside = !crosses_knee && high >= low && low >= code - 0.499 && high <= code + 0.499;
        low = high;
        if inside { code as u8 } else { SLOW }
    }).collect::<Vec<_>>().into_boxed_slice();
    let thresholds = std::array::from_fn(|code| {
        let target = (code + 1) as i32;
        let s = (code as f64 + 0.5) / 255.0;
        let approx = (if s <= 0.04045 { s / 12.92 } else { ((s + 0.055) / 1.055).powf(2.4) }) as f32;
        let mut bits = approx.to_bits();
        while bits > 0 && ((transfer(f32::from_bits(bits - 1)) + 0.5) as i32) >= target {
            bits -= 1;
        }
        while ((transfer(f32::from_bits(bits)) + 0.5) as i32) < target {
            bits += 1;
        }
        f32::from_bits(bits)
    });
    (table, thresholds)
}

#[derive(Clone, Copy)]
pub(crate) struct PreviewEncoder(&'static [u8], &'static [f32; 255]);

impl PreviewEncoder {
    /// Resolve once per frame, before locking the Android output bitmap.
    /// Only the caller that actually built the table reports the cold cost.
    pub(crate) fn prepare() -> (Self, Option<u64>) {
        static TABLES: OnceLock<(Box<[u8]>, [f32; 255])> = OnceLock::new();
        let mut build_us = None;
        let (table, thresholds) = TABLES.get_or_init(|| {
            let start = Instant::now();
            let built = build_tables();
            build_us = Some(start.elapsed().as_micros() as u64);
            built
        });
        (Self(table, thresholds), build_us)
    }

    #[inline]
    fn byte(self, v: f32) -> u8 {
        if !(v > 0.0) { return 0; }
        if v >= 1.0 { return 255; }
        let index = (v.to_bits() >> SHIFT).wrapping_sub(FIRST) as usize;
        if let Some(&code) = self.0.get(index) {
            if code != SLOW { return code; }
        }
        let mut lo = 0usize;
        let mut hi = 255usize;
        while lo < hi {
            let mid = (lo + hi) >> 1;
            if v >= self.1[mid] {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        lo as u8
    }

    pub(crate) fn write(self, pixels: &[f32], out: &mut [u8], stride: usize, width: usize, height: usize) {
        self.write_rows(pixels, out, stride, width, height, Bands::for_pixels(pixels.len()/3));
    }

    pub(crate) fn write_rows(self, pixels: &[f32], out: &mut [u8], stride: usize, width: usize, height: usize, bands: Bands) {
        if width == 0 || height == 0 { return; }
        assert_eq!(width.checked_mul(height).and_then(|n| n.checked_mul(3)), Some(pixels.len()));
        let row_bytes = width.checked_mul(4).expect("preview row overflow");
        assert!(stride >= row_bytes && out.len().checked_sub(row_bytes).is_some_and(|n| n / stride >= height - 1));
        // Only split at row boundaries. Padding after the last row can be
        // absent, and any extra bytes after the last pixel remain untouched.
        let stripes = bands.stripes().min(height);
        if stripes <= 1 {
            self.encode(pixels, out, stride, width);
            return;
        }
        let rows_per = height / stripes;
        let mut items = Vec::with_capacity(stripes);
        let mut rem_src = pixels;
        let mut rem_dst = out;
        for _ in 0..stripes - 1 {
            let (s_head, s_tail) = rem_src.split_at(rows_per * width * 3);
            let (d_head, d_tail) = rem_dst.split_at_mut(rows_per * stride);
            items.push((s_head, d_head));
            rem_src = s_tail;
            rem_dst = d_tail;
        }
        items.push((rem_src, rem_dst));
        bands.run_many(items, |(src, dst)| self.encode(src, dst, stride, width));
    }

    fn encode(self, pixels: &[f32], out: &mut [u8], stride: usize, width: usize) {
        let row_bytes = width * 4;
        for (src, row) in pixels.chunks_exact(width * 3).zip(out.chunks_mut(stride)) {
            for (rgb, dst) in src.chunks_exact(3).zip(row[..row_bytes].chunks_exact_mut(4)) {
                dst.copy_from_slice(&[self.byte(rgb[0]), self.byte(rgb[1]), self.byte(rgb[2]), 255]);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reference(v: f32) -> u8 {
        let x = (v as f64).clamp(0., 1.);
        let s = if x <= 0.0031308 { x * 12.92 } else { 1.055 * x.powf(1.0 / 2.4) - 0.055 };
        ((s * 255. + 0.5) as i32).clamp(0, 255) as u8
    }

    #[test]
    fn preview_intervals_match_f64_at_edges_and_all_rounding_transitions() {
        let (encoder, _) = PreviewEncoder::prepare();
        assert_eq!(encoder.0.len(), 32768);
        assert!(encoder.0.iter().filter(|&&v| v != SLOW).count() > 24000);
        assert!(PreviewEncoder::prepare().1.is_none());
        let check = |v: f32| assert_eq!(encoder.byte(v), reference(v), "sample {v:?}");
        for key in FIRST..=END {
            let bits = key << SHIFT;
            for i in [bits - 1, bits, bits + 1, bits + 2048] { check(f32::from_bits(i)); }
        }
        for code in 0..255 {
            let s = (code as f64 + 0.5) / 255.;
            let v = if s <= 0.04045 { s / 12.92 } else { ((s + 0.055) / 1.055).powf(2.4) };
            let bits = (v as f32).to_bits();
            for i in bits-8..=bits+8 { check(f32::from_bits(i)); }
        }
        let knee = (KNEE as f32).to_bits();
        for i in knee-128..=knee+128 { check(f32::from_bits(i)); }
        for v in [f32::MIN, -1., -0., 0., f32::MIN_POSITIVE, 1., 9., f32::MAX,
                  f32::NAN, f32::INFINITY, f32::NEG_INFINITY] { check(v); }
    }

    #[test]
    fn preview_padded_rows_and_packed_output_match_independent_oracle() {
        let (w, h) = (257, 33);
        let stride = w * 4 + 17;
        let mut seed = 41u32;
        let src: Vec<_> = (0..w*h*3).map(|_| {
            seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
            seed as f32 / u32::MAX as f32 * 1.5 - 0.25
        }).collect();
        let mut out = vec![0xab; stride * (h-1) + w * 4];
        super::super::linear_srgb_to_rgba8_into(&src, &mut out, stride, w, h);
        let packed = super::super::linear_srgb_to_rgba8(&src);
        for (i, rgb) in src.chunks_exact(3).enumerate() {
            let expected = [reference(rgb[0]), reference(rgb[1]), reference(rgb[2]), 255];
            let dst = (i / w) * stride + (i % w) * 4;
            assert_eq!(&packed[i*4..][..4], &expected);
            assert_eq!(&out[dst..][..4], &expected);
        }
        for row in out.chunks(stride) { assert!(row[w*4..].iter().all(|&b| b == 0xab)); }
        let mut padded = vec![0xab; stride * (h + 1)];
        super::super::linear_srgb_to_rgba8_into(&src, &mut padded, stride, w, h);
        assert_eq!(&padded[..out.len()], out);
        assert!(padded[out.len()..].iter().all(|&b| b == 0xab));
    }

    #[test]
    fn long_strided_preview_matches_serial_including_padding_and_final_row() {
        let (w,h) = (769, 1025);
        let stride = w*4+7;
        let data: Vec<_> = (0..w*h*3).map(|i| (i%1275) as f32/1024. - 0.1).collect();
        let mut expected = vec![0xa7; stride*h-7];
        let mut actual = expected.clone();
        let encoder = PreviewEncoder::prepare().0;
        encoder.encode(&data,&mut expected,stride,w);
        encoder.write(&data,&mut actual,stride,w,h);
        assert!(actual==expected);
    }

}
