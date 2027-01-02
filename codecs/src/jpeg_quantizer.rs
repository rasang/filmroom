//! Accelerate only the final SDR JPEG quantization. Keep bit-exact parity with
//! `(space.encode(v) * 255.0).round() as u8` for every f32 value without calling `powf`.
use crate::output_color::OutputColorSpace;
use std::sync::OnceLock;

// The key is the exponent and top eight mantissa bits of a positive f32.
// Use 24 octaves [2^-24, 1), including more buckets near black. Both
// sRGB and Display P3 have the same transfer function (different ICCs).
// Store the floor code and the in-bucket transition in one packed word.
// Every transfer used by the encoder crosses at most one threshold per
// bucket. A future steeper transfer is handled by the uncommon MULTI path.
const SHIFT: u32 = 15;
const MULTI: u32 = 1 << 31;
const MASK: u32 = (1 << SHIFT) - 1;
const FIRST: u32 = (127 - 24) << (23 - SHIFT);
const END: u32 = 127 << (23 - SHIFT);

struct QuantizerTables {
    table: Box<[u32]>,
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

    // Each hint is the code at the bucket floor. A boundary bucket
    // typically takes just one extra comparison. Use the exact threshold
    // for each step, including Adobe values in the bottom eight octaves.
    let mut code = 0;
    let table = (FIRST..END)
        .map(|key| {
            while code < 255 && thresholds[code] <= key << SHIFT { code += 1; }
            let start = key << SHIFT;
            let end = start + (1 << SHIFT);
            let cut = thresholds.get(code).copied().unwrap_or(end).min(end);
            let multi = thresholds.get(code + 1).is_some_and(|&second| second < end);
            code as u32 | ((cut - start) << 8) | if multi { MULTI } else { 0 }
        })
        .collect();
    QuantizerTables { table, thresholds }
}

#[derive(Clone, Copy)]
pub(super) struct Quantizer {
    table: &'static [u32],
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
        // A positive subnormal or a value below 2^-24 is always code zero.
        let Some(key) = (bits >> SHIFT).checked_sub(FIRST) else { return 0 };
        let packed = self.table[key as usize];
        let mut code = packed as u8;
        if packed & MULTI == 0 {
            return code + u8::from((bits & MASK) >= (packed >> 8));
        }
        while code < 255 && bits >= self.thresholds[code as usize] { code += 1; }
        code
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn every_bucket_edge_and_transfer_break_uses_the_reference_byte() {
        for space in [OutputColorSpace::Srgb, OutputColorSpace::DisplayP3, OutputColorSpace::AdobeRgb] {
            let q = Quantizer::new(space);
            assert!(q.table.iter().all(|entry| entry & MULTI == 0));
            assert_eq!(q.table.len() * 4, 24 * 1024);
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
