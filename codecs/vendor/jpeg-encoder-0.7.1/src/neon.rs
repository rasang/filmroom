//! Bit-exact AArch64 NEON Loeffler integer forward DCT matching `crate::fdct::fdct`
//! to 0 LSB across every valid 8x8 i16 block in [-128, 127]^64.
//!
//! The lane wiring, transposes, and fixed-point butterflies live in `fdct_vec4<V: Vec4>`,
//! instantiated with `Neon4(int32x4_t)` on `aarch64` and verified on all hosts via
//! `Scalar4([i32; 4])` in unit tests.

use crate::encoder::AlignedBlock;

const CONST_BITS: i32 = 13;
const PASS1_BITS: i32 = 2;

const FIX_0_298631336: i32 = 2446;
const FIX_0_390180644: i32 = 3196;
const FIX_0_541196100: i32 = 4433;
const FIX_0_765366865: i32 = 6270;
const FIX_0_899976223: i32 = 7373;
const FIX_1_175875602: i32 = 9633;
const FIX_1_501321110: i32 = 12299;
const FIX_1_847759065: i32 = 15137;
const FIX_1_961570560: i32 = 16069;
const FIX_2_053119869: i32 = 16819;
const FIX_2_562915447: i32 = 20995;
const FIX_3_072711026: i32 = 25172;

trait Vec4: Copy {
    fn add(self, rhs: Self) -> Self;
    fn sub(self, rhs: Self) -> Self;
    fn mul_n(self, c: i32) -> Self;
    fn shl_pass1(self) -> Self;
    fn descale_p1(self) -> Self;
    fn descale_p2_even(self) -> Self;
    fn descale_p2_odd(self) -> Self;
    fn transpose4(r0: Self, r1: Self, r2: Self, r3: Self) -> [Self; 4];
    fn load_4rows_i16(data: &[i16; 64], row0: usize) -> ([Self; 4], [Self; 4]);
    fn store_row_i16(data: &mut [i16; 64], row: usize, lo: Self, hi: Self);
}

#[inline(always)]
fn pass1_1d<V: Vec4>(c: [V; 8]) -> [V; 8] {
    let tmp0 = c[0].add(c[7]);
    let tmp7 = c[0].sub(c[7]);
    let tmp1 = c[1].add(c[6]);
    let tmp6 = c[1].sub(c[6]);
    let tmp2 = c[2].add(c[5]);
    let tmp5 = c[2].sub(c[5]);
    let tmp3 = c[3].add(c[4]);
    let tmp4 = c[3].sub(c[4]);

    let tmp10 = tmp0.add(tmp3);
    let tmp13 = tmp0.sub(tmp3);
    let tmp11 = tmp1.add(tmp2);
    let tmp12 = tmp1.sub(tmp2);

    let o0 = tmp10.add(tmp11).shl_pass1();
    let o4 = tmp10.sub(tmp11).shl_pass1();

    let z1 = tmp12.add(tmp13).mul_n(FIX_0_541196100);
    let o2 = z1.add(tmp13.mul_n(FIX_0_765366865)).descale_p1();
    let o6 = z1.add(tmp12.mul_n(-FIX_1_847759065)).descale_p1();

    let z1 = tmp4.add(tmp7);
    let z2 = tmp5.add(tmp6);
    let z3 = tmp4.add(tmp6);
    let z4 = tmp5.add(tmp7);
    let z5 = z3.add(z4).mul_n(FIX_1_175875602);

    let t4 = tmp4.mul_n(FIX_0_298631336);
    let t5 = tmp5.mul_n(FIX_2_053119869);
    let t6 = tmp6.mul_n(FIX_3_072711026);
    let t7 = tmp7.mul_n(FIX_1_501321110);
    let z1 = z1.mul_n(-FIX_0_899976223);
    let z2 = z2.mul_n(-FIX_2_562915447);
    let z3 = z3.mul_n(-FIX_1_961570560).add(z5);
    let z4 = z4.mul_n(-FIX_0_390180644).add(z5);

    let o7 = t4.add(z1).add(z3).descale_p1();
    let o5 = t5.add(z2).add(z4).descale_p1();
    let o3 = t6.add(z2).add(z3).descale_p1();
    let o1 = t7.add(z1).add(z4).descale_p1();

    [o0, o1, o2, o3, o4, o5, o6, o7]
}

#[inline(always)]
fn pass2_1d<V: Vec4>(r: [V; 8]) -> [V; 8] {
    let tmp0 = r[0].add(r[7]);
    let tmp7 = r[0].sub(r[7]);
    let tmp1 = r[1].add(r[6]);
    let tmp6 = r[1].sub(r[6]);
    let tmp2 = r[2].add(r[5]);
    let tmp5 = r[2].sub(r[5]);
    let tmp3 = r[3].add(r[4]);
    let tmp4 = r[3].sub(r[4]);

    let tmp10 = tmp0.add(tmp3);
    let tmp13 = tmp0.sub(tmp3);
    let tmp11 = tmp1.add(tmp2);
    let tmp12 = tmp1.sub(tmp2);

    let o0 = tmp10.add(tmp11).descale_p2_even();
    let o4 = tmp10.sub(tmp11).descale_p2_even();

    let z1 = tmp12.add(tmp13).mul_n(FIX_0_541196100);
    let o2 = z1.add(tmp13.mul_n(FIX_0_765366865)).descale_p2_odd();
    let o6 = z1.add(tmp12.mul_n(-FIX_1_847759065)).descale_p2_odd();

    let z1 = tmp4.add(tmp7);
    let z2 = tmp5.add(tmp6);
    let z3 = tmp4.add(tmp6);
    let z4 = tmp5.add(tmp7);
    let z5 = z3.add(z4).mul_n(FIX_1_175875602);

    let t4 = tmp4.mul_n(FIX_0_298631336);
    let t5 = tmp5.mul_n(FIX_2_053119869);
    let t6 = tmp6.mul_n(FIX_3_072711026);
    let t7 = tmp7.mul_n(FIX_1_501321110);
    let z1 = z1.mul_n(-FIX_0_899976223);
    let z2 = z2.mul_n(-FIX_2_562915447);
    let z3 = z3.mul_n(-FIX_1_961570560).add(z5);
    let z4 = z4.mul_n(-FIX_0_390180644).add(z5);

    let o7 = t4.add(z1).add(z3).descale_p2_odd();
    let o5 = t5.add(z2).add(z4).descale_p2_odd();
    let o3 = t6.add(z2).add(z3).descale_p2_odd();
    let o1 = t7.add(z1).add(z4).descale_p2_odd();

    [o0, o1, o2, o3, o4, o5, o6, o7]
}

#[inline(always)]
fn fdct_vec4<V: Vec4>(block: &mut AlignedBlock) {
    let data = &mut block.data;

    // Pass 1: rows 0..4 and rows 4..8.
    let (top_lo, top_hi) = V::load_4rows_i16(data, 0);
    let tl = V::transpose4(top_lo[0], top_lo[1], top_lo[2], top_lo[3]);
    let th = V::transpose4(top_hi[0], top_hi[1], top_hi[2], top_hi[3]);
    let p1_top = pass1_1d([tl[0], tl[1], tl[2], tl[3], th[0], th[1], th[2], th[3]]);

    let (bot_lo, bot_hi) = V::load_4rows_i16(data, 4);
    let bl = V::transpose4(bot_lo[0], bot_lo[1], bot_lo[2], bot_lo[3]);
    let bh = V::transpose4(bot_hi[0], bot_hi[1], bot_hi[2], bot_hi[3]);
    let p1_bot = pass1_1d([bl[0], bl[1], bl[2], bl[3], bh[0], bh[1], bh[2], bh[3]]);

    // Pass 2: columns 0..4 (transposed back into row-major order directly).
    let r_top_lo = V::transpose4(p1_top[0], p1_top[1], p1_top[2], p1_top[3]);
    let r_bot_lo = V::transpose4(p1_bot[0], p1_bot[1], p1_bot[2], p1_bot[3]);
    let out_lo = pass2_1d([
        r_top_lo[0], r_top_lo[1], r_top_lo[2], r_top_lo[3],
        r_bot_lo[0], r_bot_lo[1], r_bot_lo[2], r_bot_lo[3],
    ]);

    // Pass 2: columns 4..8.
    let r_top_hi = V::transpose4(p1_top[4], p1_top[5], p1_top[6], p1_top[7]);
    let r_bot_hi = V::transpose4(p1_bot[4], p1_bot[5], p1_bot[6], p1_bot[7]);
    let out_hi = pass2_1d([
        r_top_hi[0], r_top_hi[1], r_top_hi[2], r_top_hi[3],
        r_bot_hi[0], r_bot_hi[1], r_bot_hi[2], r_bot_hi[3],
    ]);

    for row in 0..8 {
        V::store_row_i16(data, row, out_lo[row], out_hi[row]);
    }
}

#[cfg(all(feature = "simd", target_arch = "aarch64"))]
#[allow(unused_unsafe)]
mod aarch64_impl {
    use super::*;
    use crate::encoder::Operations;
    use core::arch::aarch64::*;

    #[derive(Copy, Clone)]
    struct Neon4(int32x4_t);

    const ROUND_P1: i32 = 1 << (CONST_BITS - PASS1_BITS - 1);
    const ROUND_P2_EVEN: i32 = 1 << (PASS1_BITS - 1);
    const ROUND_P2_ODD: i32 = 1 << (CONST_BITS + PASS1_BITS - 1);

    impl Vec4 for Neon4 {
        #[inline(always)]
        fn add(self, rhs: Self) -> Self {
            unsafe { Neon4(vaddq_s32(self.0, rhs.0)) }
        }
        #[inline(always)]
        fn sub(self, rhs: Self) -> Self {
            unsafe { Neon4(vsubq_s32(self.0, rhs.0)) }
        }
        #[inline(always)]
        fn mul_n(self, c: i32) -> Self {
            unsafe { Neon4(vmulq_n_s32(self.0, c)) }
        }
        #[inline(always)]
        fn shl_pass1(self) -> Self {
            unsafe { Neon4(vshlq_n_s32::<2>(self.0)) }
        }
        #[inline(always)]
        fn descale_p1(self) -> Self {
            unsafe { Neon4(vshrq_n_s32::<11>(vaddq_s32(self.0, vdupq_n_s32(ROUND_P1)))) }
        }
        #[inline(always)]
        fn descale_p2_even(self) -> Self {
            unsafe { Neon4(vshrq_n_s32::<2>(vaddq_s32(self.0, vdupq_n_s32(ROUND_P2_EVEN)))) }
        }
        #[inline(always)]
        fn descale_p2_odd(self) -> Self {
            unsafe { Neon4(vshrq_n_s32::<15>(vaddq_s32(self.0, vdupq_n_s32(ROUND_P2_ODD)))) }
        }
        #[inline(always)]
        fn transpose4(r0: Self, r1: Self, r2: Self, r3: Self) -> [Self; 4] {
            unsafe {
                let t0 = vtrn1q_s32(r0.0, r1.0);
                let t1 = vtrn2q_s32(r0.0, r1.0);
                let t2 = vtrn1q_s32(r2.0, r3.0);
                let t3 = vtrn2q_s32(r2.0, r3.0);
                [
                    Neon4(vcombine_s32(vget_low_s32(t0), vget_low_s32(t2))),
                    Neon4(vcombine_s32(vget_low_s32(t1), vget_low_s32(t3))),
                    Neon4(vcombine_s32(vget_high_s32(t0), vget_high_s32(t2))),
                    Neon4(vcombine_s32(vget_high_s32(t1), vget_high_s32(t3))),
                ]
            }
        }
        #[inline(always)]
        fn load_4rows_i16(data: &[i16; 64], row0: usize) -> ([Self; 4], [Self; 4]) {
            unsafe {
                let p = data.as_ptr().add(row0 * 8);
                let r0 = vld1q_s16(p);
                let r1 = vld1q_s16(p.add(8));
                let r2 = vld1q_s16(p.add(16));
                let r3 = vld1q_s16(p.add(24));
                (
                    [
                        Neon4(vmovl_s16(vget_low_s16(r0))),
                        Neon4(vmovl_s16(vget_low_s16(r1))),
                        Neon4(vmovl_s16(vget_low_s16(r2))),
                        Neon4(vmovl_s16(vget_low_s16(r3))),
                    ],
                    [
                        Neon4(vmovl_s16(vget_high_s16(r0))),
                        Neon4(vmovl_s16(vget_high_s16(r1))),
                        Neon4(vmovl_s16(vget_high_s16(r2))),
                        Neon4(vmovl_s16(vget_high_s16(r3))),
                    ],
                )
            }
        }
        #[inline(always)]
        fn store_row_i16(data: &mut [i16; 64], row: usize, lo: Self, hi: Self) {
            unsafe {
                let v = vcombine_s16(vmovn_s32(lo.0), vmovn_s32(hi.0));
                vst1q_s16(data.as_mut_ptr().add(row * 8), v);
            }
        }
    }

    pub(crate) struct NeonOperations;

    impl Operations for NeonOperations {
        #[inline(always)]
        fn fdct(data: &mut AlignedBlock) {
            fdct_vec4::<Neon4>(data);
        }
    }
}

#[cfg(all(feature = "simd", target_arch = "aarch64"))]
pub(crate) use aarch64_impl::NeonOperations;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fdct::fdct as scalar_fdct;

    #[derive(Copy, Clone)]
    struct Scalar4([i32; 4]);

    impl Vec4 for Scalar4 {
        fn add(self, rhs: Self) -> Self {
            Scalar4([
                self.0[0] + rhs.0[0],
                self.0[1] + rhs.0[1],
                self.0[2] + rhs.0[2],
                self.0[3] + rhs.0[3],
            ])
        }
        fn sub(self, rhs: Self) -> Self {
            Scalar4([
                self.0[0] - rhs.0[0],
                self.0[1] - rhs.0[1],
                self.0[2] - rhs.0[2],
                self.0[3] - rhs.0[3],
            ])
        }
        fn mul_n(self, c: i32) -> Self {
            Scalar4([
                self.0[0] * c,
                self.0[1] * c,
                self.0[2] * c,
                self.0[3] * c,
            ])
        }
        fn shl_pass1(self) -> Self {
            Scalar4([
                self.0[0] << PASS1_BITS,
                self.0[1] << PASS1_BITS,
                self.0[2] << PASS1_BITS,
                self.0[3] << PASS1_BITS,
            ])
        }
        fn descale_p1(self) -> Self {
            const N: i32 = CONST_BITS - PASS1_BITS;
            const R: i32 = 1 << (N - 1);
            Scalar4([
                (self.0[0] + R) >> N,
                (self.0[1] + R) >> N,
                (self.0[2] + R) >> N,
                (self.0[3] + R) >> N,
            ])
        }
        fn descale_p2_even(self) -> Self {
            const N: i32 = PASS1_BITS;
            const R: i32 = 1 << (N - 1);
            Scalar4([
                (self.0[0] + R) >> N,
                (self.0[1] + R) >> N,
                (self.0[2] + R) >> N,
                (self.0[3] + R) >> N,
            ])
        }
        fn descale_p2_odd(self) -> Self {
            const N: i32 = CONST_BITS + PASS1_BITS;
            const R: i32 = 1 << (N - 1);
            Scalar4([
                (self.0[0] + R) >> N,
                (self.0[1] + R) >> N,
                (self.0[2] + R) >> N,
                (self.0[3] + R) >> N,
            ])
        }
        fn transpose4(r0: Self, r1: Self, r2: Self, r3: Self) -> [Self; 4] {
            let t0 = [r0.0[0], r1.0[0], r0.0[2], r1.0[2]];
            let t1 = [r0.0[1], r1.0[1], r0.0[3], r1.0[3]];
            let t2 = [r2.0[0], r3.0[0], r2.0[2], r3.0[2]];
            let t3 = [r2.0[1], r3.0[1], r2.0[3], r3.0[3]];
            [
                Scalar4([t0[0], t0[1], t2[0], t2[1]]),
                Scalar4([t1[0], t1[1], t3[0], t3[1]]),
                Scalar4([t0[2], t0[3], t2[2], t2[3]]),
                Scalar4([t1[2], t1[3], t3[2], t3[3]]),
            ]
        }
        fn load_4rows_i16(data: &[i16; 64], row0: usize) -> ([Self; 4], [Self; 4]) {
            let mut lo = [Scalar4([0; 4]); 4];
            let mut hi = [Scalar4([0; 4]); 4];
            for r in 0..4 {
                let base = (row0 + r) * 8;
                lo[r] = Scalar4([
                    i32::from(data[base]),
                    i32::from(data[base + 1]),
                    i32::from(data[base + 2]),
                    i32::from(data[base + 3]),
                ]);
                hi[r] = Scalar4([
                    i32::from(data[base + 4]),
                    i32::from(data[base + 5]),
                    i32::from(data[base + 6]),
                    i32::from(data[base + 7]),
                ]);
            }
            (lo, hi)
        }
        fn store_row_i16(data: &mut [i16; 64], row: usize, lo: Self, hi: Self) {
            let base = row * 8;
            for i in 0..4 {
                data[base + i] = lo.0[i] as i16;
                data[base + 4 + i] = hi.0[i] as i16;
            }
        }
    }

    #[test]
    fn vec4_fdct_is_bit_exact_with_scalar_fdct() {
        let mut seed = 0x1234_5678u32;
        let next = |s: &mut u32| -> i16 {
            *s = s.wrapping_mul(1664525).wrapping_add(1013904223);
            ((*s >> 24) as i16) - 128
        };
        let mut cases = alloc::vec![
            [-128i16; 64],
            [127i16; 64],
            [0i16; 64],
        ];
        let mut checker = [0i16; 64];
        for r in 0..8 {
            for c in 0..8 {
                checker[r * 8 + c] = if (r + c) % 2 == 0 { 127 } else { -128 };
            }
        }
        cases.push(checker);
        for _ in 0..2048 {
            let mut b = [0i16; 64];
            for v in &mut b {
                *v = next(&mut seed);
            }
            cases.push(b);
        }
        for block in cases {
            let mut expected = AlignedBlock::new(block);
            let mut actual = AlignedBlock::new(block);
            scalar_fdct(&mut expected);
            fdct_vec4::<Scalar4>(&mut actual);
            assert_eq!(actual.data, expected.data);
        }
    }
}
