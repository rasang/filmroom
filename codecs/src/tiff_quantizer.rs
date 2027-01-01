//! Exact, device-local linear-to-16-bit thresholds. The transfer operation
//! runs only at table construction. No interpolation of pixel output: high
//! mantissa bits merely narrow the range of integer thresholds to search.
use crate::output_color::OutputColorSpace;
use std::sync::OnceLock;

const SHIFT: u32 = 12;
const FIRST: u32 = (127 - 40) << (23 - SHIFT);
const END: u32 = 127 << (23 - SHIFT);

pub(super) struct Quantizer {
    edges: Box<[u32]>,
    first_code: Box<[u16]>,
}

impl Quantizer {
    fn build(space: OutputColorSpace) -> Self {
        // One extra entry at either end makes both neighboring comparisons
        // valid even at codes 0 and 65535. Use the actual f32 reference for
        // tie-breaking, including the shoulder and the Adobe RGB exponent.
        let encode = |bits| (space.encode(f32::from_bits(bits)) * 65535.).round() as u16;
        let mut edges = Vec::with_capacity(65537);
        edges.push(0);
        for code in 1..=u16::MAX {
            let mut lo = edges[usize::from(code) - 1];
            let mut hi = 1f32.to_bits();
            while lo < hi {
                let mid = lo + (hi - lo) / 2;
                if encode(mid) >= code {
                    hi = mid;
                } else {
                    lo = mid + 1;
                }
            }
            edges.push(lo);
        }
        edges.push(u32::MAX);
        let mut code = 0;
        let first_code = (FIRST..=END).map(|key| {
            while edges[code + 1] <= key << SHIFT { code += 1; }
            code as u16
        }).collect();
        Self { edges: edges.into_boxed_slice(), first_code }
    }

    pub(super) fn get(space: OutputColorSpace) -> &'static Self {
        static SRGB: OnceLock<Quantizer> = OnceLock::new();
        static ADOBE: OnceLock<Quantizer> = OnceLock::new();
        match space {
            OutputColorSpace::AdobeRgb => &ADOBE,
            _ => &SRGB,
        }.get_or_init(|| Self::build(space))
    }

    #[inline]
    pub(super) fn word(&self, v: f32) -> u16 {
        debug_assert!(v.is_finite() && v > 0. && v < 1.);
        let b = v.to_bits();
        let key = (b >> SHIFT).saturating_sub(FIRST) as usize;
        let lo = u32::from(self.first_code[key]);
        let hi = u32::from(self.first_code[key + 1]);
        let fraction = b & ((1 << SHIFT) - 1);
        let mut c = (lo + (((hi - lo) * fraction) >> SHIFT)) as usize;
        while b < self.edges[c] { c -= 1; }
        while b >= self.edges[c + 1] { c += 1; }
        c as u16
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn all_half_code_boundaries_match_device_transfer() {
        for space in [OutputColorSpace::Srgb, OutputColorSpace::AdobeRgb] {
            let q = Quantizer::get(space);
            let check = |bits| {
                let v = f32::from_bits(bits);
                if v > 0. && v < 1. {
                    assert_eq!(q.word(v), (space.encode(v) * 65535.).round() as u16, "{space:?} {v}");
                }
            };
            for &bits in &q.edges[1..=65535] {
                for delta in -4..=4 { check(bits.wrapping_add_signed(delta)); }
            }
            for key in FIRST..END {
                for suffix in [0, 1, 2051, 4095] { check((key << SHIFT) | suffix); }
            }
            check(1);
            for delta in -32..=32 { check(0.0031308f32.to_bits().wrapping_add_signed(delta)); }
        }
        assert!(std::ptr::eq(
            Quantizer::get(OutputColorSpace::Srgb), Quantizer::get(OutputColorSpace::DisplayP3)
        ));
    }
}
