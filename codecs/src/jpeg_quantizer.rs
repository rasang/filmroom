//! Accelerate only the final SDR JPEG quantization. Keep bit-exact parity with
//! `(space.encode(v) * 255.0).round() as u8` for every f32 value without calling `powf`.
use crate::output_color::OutputColorSpace;
use std::sync::OnceLock;

// The key is the exponent and top eleven mantissa bits of a positive f32.
// Use 16 octaves [2^-16, 1), including more buckets near black. Both
// sRGB and Display P3 have the same transfer function (different ICCs).
const SHIFT: u32 = 12;
const FIRST: u32 = (127 - 16) << (23 - SHIFT);
const END: u32 = 127 << (23 - SHIFT);
const SLOW: u8 = 255;

struct QuantizerTables {
    table: Box<[u8]>,
    // Exact smallest f32 bit patterns in (0.0, 1.0] whose rounded byte is >= code (1..=255).
    thresholds: [u32; 255],
}

fn build_tables(space: OutputColorSpace) -> QuantizerTables {
    let encode_u8 = |bits: u32| -> u8 { (space.encode(f32::from_bits(bits)) * 255.0).round() as u8 };
    let one_bits = 1.0f32.to_bits();
    let mut thresholds = [0u32; 255];
    let mut lo_start = 1u32;
    for c in 1u8..=255 {
        let mut lo = lo_start;
        let mut hi = one_bits;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            if encode_u8(mid) >= c {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        thresholds[usize::from(c) - 1] = lo;
        lo_start = lo;
    }

    let encode = |key: u32| space.encode(f32::from_bits(key << SHIFT)) * 255.;
    let mut low = encode(FIRST);
    let table = (FIRST..END)
        .map(|key| {
            let high = encode(key + 1);
            // Both monotone endpoints must round to the same code, with
            // a guard for libm rounding and the sRGB shoulder. No interpolation.
            let code = low.round();
            let inside = low >= code - 0.499 && high <= code + 0.499 && high >= low && code < 255.0;
            low = high;
            if inside { code as u8 } else { SLOW }
        })
        .collect::<Vec<_>>()
        .into_boxed_slice();
    QuantizerTables { table, thresholds }
}

#[derive(Clone, Copy)]
pub(super) struct Quantizer {
    table: &'static [u8],
    thresholds: &'static [u32; 255],
}

impl Quantizer {
    pub(super) fn new(space: OutputColorSpace) -> Self {
        static SRGB: OnceLock<QuantizerTables> = OnceLock::new();
        static ADOBE: OnceLock<QuantizerTables> = OnceLock::new();
        let storage = match space {
            OutputColorSpace::AdobeRgb => &ADOBE,
            OutputColorSpace::Srgb | OutputColorSpace::DisplayP3 => &SRGB,
        };
        let tables = storage.get_or_init(|| build_tables(space));
        Self {
            table: &tables.table,
            thresholds: &tables.thresholds,
        }
    }

    #[inline(always)]
    pub(super) fn byte(self, v: f32) -> u8 {
        if !(v > 0.0) {
            return 0;
        }
        if v >= 1.0 {
            return 255;
        }
        let bits = v.to_bits();
        let key = (bits >> SHIFT).wrapping_sub(FIRST) as usize;
        if let Some(&code) = self.table.get(key) {
            if code != SLOW {
                return code;
            }
        }
        // Boundary bucket or sub-2^-16 positive value: 8-step binary search over exact
        // IEEE-754 f32 thresholds — bit-exact with `space.encode(v)` with zero `powf` calls.
        self.byte_exact(bits)
    }

    #[cold]
    #[inline(never)]
    fn byte_exact(self, bits: u32) -> u8 {
        if bits < self.thresholds[0] {
            return 0;
        }
        let mut lo = 0usize;
        let mut hi = 255usize;
        while lo < hi {
            let mid = (lo + hi) >> 1;
            if bits >= self.thresholds[mid] {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        lo as u8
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
                for i in [bits - 1, bits, bits + 1, bits + 2048] {
                    check(f32::from_bits(i));
                }
            }
            for &t in q.thresholds {
                for delta in -8i32..=8 {
                    let bits = t.wrapping_add_signed(delta);
                    check(f32::from_bits(bits));
                }
            }
            for i in 0.0031308f32.to_bits() - 128..=0.0031308f32.to_bits() + 128 {
                check(f32::from_bits(i));
            }
            for v in [f32::MIN, -1., -0., 0., f32::MIN_POSITIVE, 1., 4., f32::MAX, f32::NAN] {
                check(v);
            }
        }
    }
}
