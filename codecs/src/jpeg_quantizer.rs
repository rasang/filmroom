//! Accelerate only the final SDR JPEG quantization. Keep the original
//! floating-point transfer function around every rounding boundary.
use crate::output_color::OutputColorSpace;
use std::sync::OnceLock;

// The key is the exponent and top eleven mantissa bits of a positive f32.
// Use 16 octaves [2^-16, 1), including more buckets near black. Both
// sRGB and Display P3 have the same transfer function (different ICCs).
const SHIFT: u32 = 12;
const FIRST: u32 = (127 - 16) << (23 - SHIFT);
const END: u32 = 127 << (23 - SHIFT);
const SLOW: u8 = 255;

#[derive(Clone, Copy)]
pub(super) struct Quantizer {
    space: OutputColorSpace,
    table: &'static [u8],
}

impl Quantizer {
    pub(super) fn new(space: OutputColorSpace) -> Self {
        static SRGB: OnceLock<Box<[u8]>> = OnceLock::new();
        static ADOBE: OnceLock<Box<[u8]>> = OnceLock::new();
        let storage = match space {
            OutputColorSpace::AdobeRgb => &ADOBE,
            OutputColorSpace::Srgb | OutputColorSpace::DisplayP3 => &SRGB,
        };
        let table = storage.get_or_init(|| {
            let encode = |key: u32| space.encode(f32::from_bits(key << SHIFT)) * 255.;
            let mut low = encode(FIRST);
            (FIRST..END).map(|key| {
                let high = encode(key + 1);
                // Both monotone endpoints must round to the same code, with
                // a guard for libm rounding and the sRGB shoulder. No interpolation.
                let code = low.round();
                let inside = low >= code - 0.499 && high <= code + 0.499 && high >= low;
                low = high;
                if inside { code as u8 } else { SLOW }
            }).collect::<Vec<_>>().into_boxed_slice()
        });
        Self { space, table }
    }

    #[inline]
    pub(super) fn byte(self, v: f32) -> u8 {
        let key = (v.to_bits() >> SHIFT).wrapping_sub(FIRST) as usize;
        if let Some(&code) = self.table.get(key) {
            if code != SLOW { return code; }
        }
        (self.space.encode(v) * 255.).round() as u8
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn every_bucket_edge_and_transfer_break_uses_the_reference_byte() {
        for space in [OutputColorSpace::Srgb, OutputColorSpace::DisplayP3, OutputColorSpace::AdobeRgb] {
            let q = Quantizer::new(space);
            let check = |v| assert_eq!(q.byte(v), (space.encode(v) * 255.).round() as u8, "{space:?} {v}");
            for key in FIRST..=END {
                let bits = key << SHIFT;
                for i in [bits-1, bits, bits+1, bits+2048] { check(f32::from_bits(i)); }
            }
            for i in 0.0031308f32.to_bits()-128..=0.0031308f32.to_bits()+128 { check(f32::from_bits(i)); }
            for v in [f32::MIN, -1., -0., 0., f32::MIN_POSITIVE, 1., 4., f32::MAX] { check(v); }
        }
    }
}
