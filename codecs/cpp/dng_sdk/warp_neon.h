// Four adjacent destinations, two f64 coordinate pairs. The vertical and
// horizontal expressions intentionally follow FilmWarpRectilinearTask's
// scalar order, even where algebraic simplification would save operations.
namespace film_neon {
struct Warp {
	const real64 *radial;
	int32 top;
	real64 minR2, maxR2, kt0, kt1;
	bool noTan, noRad, reciprocal;
	real64 centerH, centerV, invRadius, radius, scaleVInv;
	real64 srcMinH, srcMaxH, srcMinV, srcMaxV;
	int32 hMin, hMax, vMin, vMax, offset;
	using D = float64x2_t;

	struct Sample {
		int32 x, y;
		int32 fx, fy;
	};

	inline bool coordinates(int32 x, real64 dv, real64 nv, real64 scaledV, real64 vsq,
							Sample *sample) const {
		const D columns = {(real64) x, (real64) x + 1.0};
		const D dh = columns - centerH;
		const D nh = dh * invRadius;
		const D hsq = nh * nh;
		const D rr = vminq_f64(vsq + hsq, vdupq_n_f64(1.0));
		D ratio = vdupq_n_f64(1);
		if (!noRad) {
			const D r = vsqrtq_f64(vmaxq_f64(vdupq_n_f64(minR2), vminq_f64(rr, vdupq_n_f64(maxR2))));
			ratio = vdupq_n_f64(radial[top]);
			for (int i = top - 1; i >= 0; --i) ratio = ratio * r + radial[i];
			if (reciprocal) ratio = vdupq_n_f64(1.0) / ratio;
		}
		D px, py;
		if (noTan) {
			px = centerH + dh * ratio;
			py = centerV + dv * ratio;
		} else {
			const D tv = kt0 * (rr + 2.0 * vsq) + (2.0 * kt1 * nh * scaledV);
			const D th = kt1 * (rr + 2.0 * hsq) + (2.0 * kt0 * nh * scaledV);
			if (noRad) {
				px = centerH + (dh + (radius * th));
				py = centerV + (dv + (radius * tv * scaleVInv));
			} else {
				px = centerH + radius * (nh * ratio + th);
				py = centerV + radius * (nv * ratio + tv * scaleVInv);
			}
		}
		if (!std::isfinite(px[0]) || !std::isfinite(px[1]) ||
			!std::isfinite(py[0]) || !std::isfinite(py[1])) return false;
		const auto split = [&](D pos, real64 lo, real64 hi, int32 first, int32 last,
							   int32 &a, int32 &b, int32 &fa, int32 &fb) {
			pos = vminq_f64(vmaxq_f64(pos, vdupq_n_f64(lo)), vdupq_n_f64(hi));
			const D whole = vrndmq_f64(pos);
			const auto fract = vcvtq_s64_f64((pos - whole) * (real64) kResampleSubsampleCount2D);
			const auto raw = vmovn_s64(vcvtq_s64_f64(whole)) + offset;
			const auto bounded = vmin_s32(vmax_s32(raw, vdup_n_s32(first)), vdup_n_s32(last));
			const auto f = vand_u32(vceq_s32(raw, bounded), vreinterpret_u32_s32(vmovn_s64(fract)));
			a = bounded[0]; b = bounded[1]; fa = (int32) f[0]; fb = (int32) f[1];
		};
		split(px, srcMinH, srcMaxH, hMin, hMax, sample[0].x, sample[1].x, sample[0].fx, sample[1].fx);
		split(py, srcMinV, srcMaxV, vMin, vMax, sample[0].y, sample[1].y, sample[0].fy, sample[1].fy);
		return true;
	}
};

// Transpose four product vectors *before* adding. Horizontal reductions
// change rounding, so each lane accumulates all sixteen products in order.
inline F accumulate(F sum, F a, F b, F c, F d) {
	const auto ab = vtrnq_f32(a, b);
	const auto cd = vtrnq_f32(c, d);
	sum += vcombine_f32(vget_low_f32(ab.val[0]), vget_low_f32(cd.val[0]));
	sum += vcombine_f32(vget_low_f32(ab.val[1]), vget_low_f32(cd.val[1]));
	sum += vcombine_f32(vget_high_f32(ab.val[0]), vget_high_f32(cd.val[0]));
	sum += vcombine_f32(vget_high_f32(ab.val[1]), vget_high_f32(cd.val[1]));
	return sum;
}
template<int Planes>
inline void bicubic(const real32 *const src[4], const real32 *const weights[4],
					 int32 rowStep, int32 planeStep, real32 *const dst[Planes]) {
	F sums[Planes] = {};
	for (int y = 0; y < 4; ++y) {
		const F a = vld1q_f32(weights[0] + y * 4), b = vld1q_f32(weights[1] + y * 4);
		const F c = vld1q_f32(weights[2] + y * 4), d = vld1q_f32(weights[3] + y * 4);
		for (int p = 0; p < Planes; ++p) {
			const int32 at = y * rowStep + p * planeStep;
			sums[p] = accumulate(sums[p],
				a * vld1q_f32(src[0] + at), b * vld1q_f32(src[1] + at),
				c * vld1q_f32(src[2] + at), d * vld1q_f32(src[3] + at));
		}
	}
	for (int p = 0; p < Planes; ++p) vst1q_f32(dst[p], pin(sums[p]));
}
} // namespace film_neon
