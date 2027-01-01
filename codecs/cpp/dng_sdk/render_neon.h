// AArch64 only. Keep the SDK's comparison order (including ties), divide
// and square root operations. This translation unit uses -ffp-contract=off.
namespace film_neon {
using F = float32x4_t;
using I = int32x4_t;
inline F maxExact(F a, F b) { return vbslq_f32(vcgtq_f32(a, b), a, b); }
inline F pin(F a) { return NeonPin01Exact(a, vdupq_n_f32(0), vdupq_n_f32(1)); }
inline I index(F a, int32 limit) {
	return vmaxq_s32(vdupq_n_s32(0), vminq_s32(vcvtq_s32_f32(a), vdupq_n_s32(limit)));
}
inline F lerp(F a, F b, F t) { return a + t * (b - a); }

template <bool HasGamma, bool SupportOverrange>
inline void gain4(F r, F g, F b, real32 *outR, real32 *outG, real32 *outB,
				  const real32 *miw, real32 exposure, real32 gamma,
				  const GainColumns::Entry *columns, const real32 *row0, const real32 *row1,
				  real32 yf, size_t stride, int32 count) {
	const F minimum = NeonMinExact(r, NeonMinExact(g, b));
	const F maximum = maxExact(r, maxExact(g, b));
	const F raw = (miw[0] * r + miw[1] * g + miw[2] * b + miw[3] * minimum + miw[4] * maximum) * exposure;
	const auto finite = vcltq_u32(vreinterpretq_u32_f32(vabsq_f32(raw)), vdupq_n_u32(0x7f800000));
	F weight = vbslq_f32(finite, pin(raw), vdupq_n_f32(0));
	if constexpr (HasGamma) {
		for (int k = 0; k < 4; ++k) weight[k] = powf(weight[k], gamma);
	}
	const F w = weight * (real32) count;
	const I first = index(w, count - 1);
	const I last = vminq_s32(first + 1, vdupq_n_s32(count - 1));
	const F wf = w - vcvtq_f32_s32(first);
	const F xf = {columns[0].fraction, columns[1].fraction, columns[2].fraction, columns[3].fraction};
	// No speculative adjacent load at the top of the last table.
	const auto gather = [&](const real32 *row, bool high) {
		F lo, hi;
		for (int k = 0; k < 4; ++k) {
			const auto *p = row + (high ? columns[k].hi : columns[k].lo) * stride;
			lo[k] = p[first[k]];
			hi[k] = p[last[k]];
		}
		return lerp(lo, hi, wf);
	};
	const F upper = lerp(gather(row0, false), gather(row0, true), xf);
	const F lower = lerp(gather(row1, false), gather(row1, true), xf);
	const F gain = lerp(upper, lower, vdupq_n_f32(yf));
	const auto apply = [&](F a) {
		if constexpr (SupportOverrange) return a * gain;
		return pin(a * gain);
	};
	vst1q_f32(outR, apply(r));
	vst1q_f32(outG, apply(g));
	vst1q_f32(outB, apply(b));
}

inline F encodeOverrange(F x) {
	return (x * (256.0f + x)) / (256.0f * (1.0f + x));
}
inline F decodeOverrange(F x) {
	x = maxExact(x, vdupq_n_f32(0));
	return 16.0f * ((8.0f * x) - 8.0f + vsqrtq_f32(64.0f * x * x - 127.0f * x + 64.0f));
}

struct HsvDelta {
	F hue, sat, val;
};
inline HsvDelta blend(HsvDelta a, HsvDelta b, F t) {
	const F s = 1.0f - t;
	return {s * a.hue + t * b.hue, s * a.sat + t * b.sat, s * a.val + t * b.val};
}
struct RowPair {
	HsvDelta low, high;
};
inline RowPair blend(RowPair a, RowPair b, F t) {
	return {blend(a.low, b.low, t), blend(a.high, b.high, t)};
}
inline RowPair entries(const dng_hue_sat_map::HSBModify *base, I offsets) {
	RowPair values;
	for (int i = 0; i < 4; ++i) {
		const auto *p = base + offsets[i];
		values.low.hue[i] = p[0].fHueShift;
		values.low.sat[i] = p[0].fSatScale;
		values.low.val[i] = p[0].fValScale;
		values.high.hue[i] = p[1].fHueShift;
		values.high.sat[i] = p[1].fSatScale;
		values.high.val[i] = p[1].fValScale;
	}
	return values;
}

// Return false without writing on unusual hue offsets. The scalar path
// handles arbitrary turns and preserves DNG_HSVtoRGB's remainder rules.
template <bool Is25D, bool SupportOverrange, bool HasTable>
inline bool hue4(F r, F g, F b, real32 *outR, real32 *outG, real32 *outB,
				 const dng_hue_sat_map::HSBModify *base, int32 hues, int32 sats,
				 int32 vals, const dng_1d_table *encode, const dng_1d_table *decode) {
	const F zero = vdupq_n_f32(0), one = vdupq_n_f32(1);
	if constexpr (SupportOverrange) {
		r = maxExact(r, zero);
		g = maxExact(g, zero);
		b = maxExact(b, zero);
		if constexpr (!Is25D) {
			r = encodeOverrange(r);
			g = encodeOverrange(g);
			b = encodeOverrange(b);
		}
	}
	F v = maxExact(r, maxExact(g, b));
	const F gap = v - NeonMinExact(r, NeonMinExact(g, b));
	const auto chromatic = vcgtq_f32(gap, zero);
	const auto red = vceqq_f32(r, v);
	const auto green = vceqq_f32(g, v);
	const F diff = vbslq_f32(red, g - b, vbslq_f32(green, b - r, r - g));
	const F h0 = diff / vbslq_f32(chromatic, gap, one);
	F h = vbslq_f32(red, vbslq_f32(vcltq_f32(h0, zero), h0 + 6.0f, h0),
					vbslq_f32(green, 2.0f + h0, 4.0f + h0));
	h = vbslq_f32(chromatic, h, zero);
	F s = vbslq_f32(chromatic, gap / vbslq_f32(chromatic, v, one), zero);

	const F hs = h * (hues < 2 ? 0.0f : hues * (1.0f / 6.0f));
	const F ss = s * (real32) (sats - 1);
	const I ih = index(hs, hues - 1), is = index(ss, sats - 2);
	const I next = vbslq_s32(vceqq_s32(ih, vdupq_n_s32(hues - 1)), vdupq_n_s32(0), ih + 1);
	const F hf = hs - vcvtq_f32_s32(ih);
	const F sf = ss - vcvtq_f32_s32(is);
	const auto atValue = [&](I offset) {
		return blend(entries(base, offset + ih * sats + is),
					 entries(base, offset + next * sats + is), hf);
	};
	RowPair pair;
	if constexpr (Is25D) {
		pair = atValue(vdupq_n_s32(0));
	} else {
		if constexpr (HasTable) v = FilmLookup4(*encode, pin(v));
		const F vs = v * (real32) (vals - 1);
		const I iv = index(vs, vals - 2);
		const int32 stride = hues * sats;
		pair = blend(atValue(iv * stride), atValue((iv + 1) * stride), vs - vcvtq_f32_s32(iv));
	}
	const auto delta = blend(pair.low, pair.high, sf);
	h += delta.hue * (6.0f / 360.0f);
	s = NeonMinExact(s * delta.sat, one);
	v = pin(v * delta.val);
	if constexpr (HasTable) v = FilmLookup4(*decode, v);
	const auto inRange = vandq_u32(vcgtq_f32(h, vdupq_n_f32(-6)), vcltq_f32(h, vdupq_n_f32(12)));
	if (!vminvq_u32(inRange)) return false;
	h = vbslq_f32(vcltq_f32(h, zero), h + 6.0f,
				 vbslq_f32(vcgeq_f32(h, vdupq_n_f32(6)), h - 6.0f, h));
	const I sector = vcvtq_s32_f32(h);
	const auto at = [&](int i) { return vceqq_s32(sector, vdupq_n_s32(i)); };
	const F f = h - vcvtq_f32_s32(sector);
	const F t = vbslq_f32(vtstq_s32(sector, vdupq_n_s32(1)), f, 1.0f - f);
	const F low = v * (1.0f - s), middle = v * (1.0f - s * t);
	const auto colorful = vcgtq_f32(s, zero);
	r = vbslq_f32(at(1) | at(4), middle, vbslq_f32(at(2) | at(3), low, v));
	g = vbslq_f32(at(1) | at(2), v, vbslq_f32(at(4) | at(5), low, middle));
	b = vbslq_f32(at(2) | at(5), middle, vbslq_f32(at(3) | at(4), v, low));
	const auto output = [&](F a) {
		a = vbslq_f32(colorful, a, v);
		if constexpr (SupportOverrange && !Is25D) return decodeOverrange(a);
		return a;
	};
	vst1q_f32(outR, output(r));
	vst1q_f32(outG, output(g));
	vst1q_f32(outB, output(b));
	return true;
}
} // namespace film_neon
