//! Exact integer conversion from jpeg-encoder's rgb_to_ycbcr. In particular,
//! ties use the encoder's 0x7fff bias, not a rounding shift (0x8000).
use std::arch::aarch64::*;

#[inline(always)]
pub(super) fn ycbcr16(rgb: &[u8; 48]) -> [[u8; 16]; 3] {
    #[inline(always)]
    unsafe fn eight(r: uint8x8_t, g: uint8x8_t, b: uint8x8_t) -> [uint8x8_t; 3] {
        // SAFETY: NEON is part of the Android arm64 baseline. All terms are
        // nonnegative u16 products, combined in u32 with the signed offsets.
        unsafe {
            let r = vmovl_u8(r);
            let g = vmovl_u8(g);
            let b = vmovl_u8(b);
            let four = |r, g, b| {
                let y = vaddq_u32(
                    vaddq_u32(vmull_n_u16(r, 19595), vmull_n_u16(g, 38470)),
                    vaddq_u32(vmull_n_u16(b, 7471), vdupq_n_u32(0x7fff)),
                );
                let bias = vdupq_n_u32((128 << 16) + 0x7fff);
                let cb = vsubq_u32(
                    vaddq_u32(bias, vmull_n_u16(b, 32768)),
                    vaddq_u32(vmull_n_u16(r, 11059), vmull_n_u16(g, 21709)),
                );
                let cr = vsubq_u32(
                    vaddq_u32(bias, vmull_n_u16(r, 32768)),
                    vaddq_u32(vmull_n_u16(g, 27439), vmull_n_u16(b, 5329)),
                );
                [
                    vshrn_n_u32::<16>(y),
                    vshrn_n_u32::<16>(cb),
                    vshrn_n_u32::<16>(cr),
                ]
            };
            let lo = four(vget_low_u16(r), vget_low_u16(g), vget_low_u16(b));
            let hi = four(vget_high_u16(r), vget_high_u16(g), vget_high_u16(b));
            std::array::from_fn(|i| vmovn_u16(vcombine_u16(lo[i], hi[i])))
        }
    }
    // SAFETY: vld3 reads exactly three interleaved vectors (48 bytes).
    // Each store targets one full 16-byte plane in a separate output array.
    unsafe {
        let c = vld3q_u8(rgb.as_ptr());
        let lo = eight(vget_low_u8(c.0), vget_low_u8(c.1), vget_low_u8(c.2));
        let hi = eight(vget_high_u8(c.0), vget_high_u8(c.1), vget_high_u8(c.2));
        let mut out = [[0; 16]; 3];
        for i in 0..3 {
            vst1q_u8(out[i].as_mut_ptr(), vcombine_u8(lo[i], hi[i]));
        }
        out
    }
}

#[test]
fn all_rgb_values_match_encoder() {
    for base in (0u32..1 << 24).step_by(16) {
        let mut rgb = [0; 48];
        for (i, pixel) in rgb.chunks_exact_mut(3).enumerate() {
            pixel.copy_from_slice(&(base + i as u32).to_le_bytes()[..3]);
        }
        let [y, cb, cr] = ycbcr16(&rgb);
        for (i, p) in rgb.chunks_exact(3).enumerate() {
            assert_eq!(
                (y[i], cb[i], cr[i]),
                jpeg_encoder::rgb_to_ycbcr(p[0], p[1], p[2])
            );
        }
    }
}
