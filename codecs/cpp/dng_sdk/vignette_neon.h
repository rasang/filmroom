namespace film_neon {
// Keep the SDK's fixed-point rounding and table index truncation. Camera
// coordinates occupy a normalized range. Use the reference implementation
// for unusual geometry outside the proven widening-multiply range.
inline void vignetteMask(uint16 *dst, uint32 rows, uint32 cols, int32 stride,
						 int64 ox, int64 oy, int64 dx, int64 dy, uint32 bits,
						 const uint16 *table) {
	const auto bounded = [](int64 origin, int64 step, uint32 count) {
		constexpr int64 limit = (int64) 1 << 45;
		const __int128 end = origin + (__int128) step * count;
		return origin >= -limit && origin <= limit && end >= -limit && end <= limit;
	};
	if (bits < 1 || bits > 30 || cols < 4 ||
		!bounded(ox, dx, cols) || !bounded(oy, dy, rows)) {
		RefVignetteMask16(dst, rows, cols, stride, ox, oy, dx, dy, bits, table);
		return;
	}
	const uint32 shift = 32 - bits;
	const uint32 limit = 1u << bits;
	for (uint32 y = 0; y < rows; ++y) {
		const int64 v = (oy + (int64) y * dy + 32768) >> 16;
		const int64 base = v * v + (1u << (shift - 1));
		const int64x2_t step = vdupq_n_s64(2 * dx);
		int64x2_t pos = {ox + 32768, ox + dx + 32768};
		const auto indices = [&](int64x2_t h) {
			const auto i = vshrn_n_s64(h, 16);
			const auto d = vmull_s32(i, i) + base;
			return vmovn_u64(vshlq_u64(vreinterpretq_u64_s64(d), vdupq_n_s64(-(int64) shift)));
		};
		uint32 x = 0;
		for (; cols - x >= 4; x += 4, pos += step + step) {
			const auto i = vminq_u32(vcombine_u32(indices(pos), indices(pos + step)), vdupq_n_u32(limit));
			for (int k = 0; k < 4; ++k) dst[x + k] = table[i[k]];
		}
		for (; x < cols; ++x) {
			const int64 h = (ox + (int64) x * dx + 32768) >> 16;
			dst[x] = table[std::min((uint32) ((base + h * h) >> shift), limit)];
		}
		dst += stride;
	}
}

inline void vignette(real32 *src, const uint16 *mask, uint32 rows, uint32 cols,
					  uint32 planes, int32 stride, int32 step, int32 maskStride,
					  uint32 bits, uint16 black) {
	if (bits > 30 || planes > 4 || step <= 0) {
		RefVignette32(src, mask, rows, cols, planes, stride, step, maskStride, bits, black);
		return;
	}
	const real32 post = (real32) black / 65535.0f;
	const real32 scale = 1.0f - post;
	const real32 inv = scale != 0.0f ? 1.0f / scale : 0.0f;
	const real32 pre = 1.0f - inv;
	const real32 norm = 1.0f / (1u << bits);
	for (uint32 y = 0; y < rows; ++y) {
		uint32 x = 0;
		for (; cols - x >= 4; x += 4) {
			const F gain = vcvtq_f32_u32(vmovl_u16(vld1_u16(mask + x))) * norm;
			for (uint32 p = 0; p < planes; ++p) {
				auto *out = src + p * step + x;
				F v = vld1q_f32(out);
				if (black) v = v * inv + pre;
				v = NeonMinExact(v * gain, vdupq_n_f32(1));
				if (black) v = v * scale + post;
				vst1q_f32(out, v);
			}
		}
		for (; x < cols; ++x) {
			const real32 gain = mask[x] * norm;
			for (uint32 p = 0; p < planes; ++p) {
				real32 &v = src[p * step + x];
				if (black) v = v * inv + pre;
				v = Min_real32(v * gain, 1.0f);
				if (black) v = v * scale + post;
			}
		}
		src += stride;
		mask += maskStride;
	}
}
} // namespace film_neon
