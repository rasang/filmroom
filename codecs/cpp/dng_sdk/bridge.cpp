// Filmroom bridge to the Adobe DNG SDK.
//
// This product includes DNG technology under license by Adobe.
//
// Every DNG is read, linearized, demosaiced and colour-rendered by the
// unmodified Adobe DNG SDK (third-party/adobe-dng-sdk). This file only adapts
// the SDK to Filmroom's private output contract:
//   * headerless little-endian float32 RGB, final orientation and default crop,
//   * scene-linear sRGB primaries (D65), BaselineExposure applied once,
//   * no tone curve and no shadow ramp (the film engine owns tone rendering).
//
// Large SDK pixel buffers beyond the caller's memory budget are backed by
// unlinked, fully pre-allocated files in the private cache directory so big
// DNGs do not exhaust RAM. C++ exceptions never cross the C ABI.

#include "dng_1d_function.h"
#include "dng_1d_table.h"
#include "dng_abort_sniffer.h"
#include "dng_area_task.h"
#include "dng_bottlenecks.h"
#include "dng_camera_profile.h"
#include "dng_color_space.h"
#include "dng_color_spec.h"
#include "dng_exceptions.h"
#include "dng_file_stream.h"
#include "dng_filter_task.h"
#include "dng_gain_map.h"
#include "dng_host.h"
#include "dng_hue_sat_map.h"
#include "dng_ifd.h"
#include "dng_image.h"
#include "dng_info.h"
#include "dng_lens_correction.h"
#include "dng_linearization_info.h"
#include "dng_memory.h"
#include "dng_memory_stream.h"
#include "dng_mosaic_info.h"
#include "dng_negative.h"
#include "dng_opcode_list.h"
#include "dng_opcodes.h"
#include "dng_orientation.h"
#include "dng_pixel_buffer.h"
#include "dng_reference.h"
#include "dng_render.h"
#include <chrono>
#include "dng_resample.h"
#include "dng_safe_arithmetic.h"
#include "dng_simple_image.h"
#include "dng_stream.h"
#include "dng_tag_values.h"
#include "dng_utils.h"
#include "dng_xmp_sdk.h"

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#endif

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <fcntl.h>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <vector>

#define FILM_EXPORT extern "C" __attribute__((visibility("default")))

extern "C" {

struct FilmDngHandle;

// Field order and types must match `Info` in src/dng_sdk.rs.
struct FilmDngInfo {
	uint32_t encoded_width;
	uint32_t encoded_height;
	uint32_t width;   // final, oriented output
	uint32_t height;
	uint32_t active_x, active_y, active_w, active_h;
	uint32_t crop_x, crop_y, crop_w, crop_h;
	uint32_t orientation;      // TIFF 1..8
	uint32_t color_planes;     // 1 = monochrome, 3 = RGB/CFA, 4 = CMYG
	uint32_t is_cfa;
	uint32_t compression;      // TIFF Compression of the main raw IFD
	uint32_t bits_per_sample;
	uint32_t sample_format;    // 1 = unsigned, 3 = float
	uint32_t has_forward_matrix;
	uint32_t dng_version;      // 0xMMmmrrpp
	uint32_t optical_flags;    // bitmask of OpticalFlags below
	double baseline_exposure;  // total EV applied by rendering
	uint64_t heap_peak_bytes;
	uint64_t disk_peak_bytes;
	char message[160];
};

// Optional Stage 3 Lensfun callbacks for native-firmware camera CFA DNGs that
// carry no embedded opcode contract. Executed in demosaiced linear camera RGB
// before dng_render applies color matrices, ProfileHueSatMap, crop, or rotation.
struct FilmLensfunHooks {
	const void *ctx;
	uint32_t has_vignette;
	uint32_t has_warp;
	int32_t (*vignette_row)(const void *ctx, uint32_t row, uint32_t col0, uint32_t cols, float *gains_out);
	int32_t (*warp_row)(const void *ctx, uint32_t crop_row, uint32_t crop_col0, uint32_t cols, double *src_xy_out);
};

}  // extern "C"

namespace {

enum Status : int32_t {
	kOk = 0,
	kCancelled = 1,
	kInvalidInput = 2,
	kUnsupported = 3,
	kMemoryBudget = 4,
	kDiskBudget = 5,
	kIoError = 6,
	kNoSpace = 7,
	kInternal = 8,
	kUnsupportedOpcode = 9,
};

// Must match FLAG_* constants in src/dng_sdk.rs.
enum OpticalFlags : uint32_t {
	kOptHasOpcodeTag        = 1u << 0,
	kOptEmbeddedDistortion  = 1u << 1,
	kOptEmbeddedTca         = 1u << 2,
	kOptEmbeddedVignetting  = 1u << 3,
	kOptOptionalSkipped     = 1u << 4,
	kOptStrippedToneCurve   = 1u << 5,
	kOptHasProfileGainTable = 1u << 6,
	kOptNonUnitScale        = 1u << 7,
	kOptStage1Warp          = 1u << 8,
	kOptStage2Warp          = 1u << 9,
	kOptStage3Warp          = 1u << 10,
};

struct CallbackError {
	int32_t status;
};

constexpr uint64_t kMiB = 1024ull * 1024ull;
// Blocks below this size always use the heap (tables, tile buffers, ...).
constexpr uint64_t kSpillThreshold = 4 * kMiB;

std::once_flag gXmpInit;
std::once_flag gSuiteInit;

#if defined(__aarch64__) || defined(__ARM_NEON)
inline float32x4_t NeonMinExact(float32x4_t x, float32x4_t y) {
	return vbslq_f32(vcltq_f32(x, y), x, y);
}

inline float32x4_t NeonPin01Exact(float32x4_t x, float32x4_t vZero, float32x4_t vOne) {
	const float32x4_t t = vbslq_f32(vcltq_f32(x, vOne), x, vOne);
	return vbslq_f32(vcgtq_f32(vZero, t), vZero, t);
}
#endif

bool RangesOverlap(const void *a, const void *b, size_t bytes) {
	const auto pa = reinterpret_cast<uintptr_t>(a);
	const auto pb = reinterpret_cast<uintptr_t>(b);
	return (pa < pb + bytes) && (pb < pa + bytes);
}

bool Disjoint3To3(const real32 *s0, const real32 *s1, const real32 *s2,
				  const real32 *d0, const real32 *d1, const real32 *d2, uint32 count) {
	const size_t bytes = (size_t) count * sizeof(real32);
	if (RangesOverlap(d0, d1, bytes) || RangesOverlap(d0, d2, bytes) || RangesOverlap(d1, d2, bytes)) {
		return false;
	}
	return !RangesOverlap(d0, s0, bytes) && !RangesOverlap(d0, s1, bytes) && !RangesOverlap(d0, s2, bytes) &&
		   !RangesOverlap(d1, s0, bytes) && !RangesOverlap(d1, s1, bytes) && !RangesOverlap(d1, s2, bytes) &&
		   !RangesOverlap(d2, s0, bytes) && !RangesOverlap(d2, s1, bytes) && !RangesOverlap(d2, s2, bytes);
}

void FilmCopyArea16_R32(const uint16 *sPtr, real32 *dPtr, uint32 rows, uint32 cols, uint32 planes,
						int32 sRowStep, int32 sColStep, int32 sPlaneStep,
						int32 dRowStep, int32 dColStep, int32 dPlaneStep, uint32 pixelRange) {
	if (rows == 0 || cols == 0 || planes == 0) return;
	const real32 scale = 1.0f / (real32) pixelRange;
	if (planes == 3 && sColStep == 3 && sPlaneStep == 1 && dColStep == 1) {
#if defined(__aarch64__) || defined(__ARM_NEON)
		const float32x4_t vScale = vdupq_n_f32(scale);
#endif
		for (uint32 row = 0; row < rows; row++) {
			const uint16 *s = sPtr;
			real32 *dR = dPtr;
			real32 *dG = dR + dPlaneStep;
			real32 *dB = dG + dPlaneStep;
			uint32 col = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
			for (; col + 8 <= cols; col += 8) {
				const uint16x8x3_t rgb = vld3q_u16(s + col * 3);
				vst1q_f32(dR + col,     vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(rgb.val[0]))),  vScale));
				vst1q_f32(dR + col + 4, vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(rgb.val[0]))), vScale));
				vst1q_f32(dG + col,     vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(rgb.val[1]))),  vScale));
				vst1q_f32(dG + col + 4, vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(rgb.val[1]))), vScale));
				vst1q_f32(dB + col,     vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(rgb.val[2]))),  vScale));
				vst1q_f32(dB + col + 4, vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(rgb.val[2]))), vScale));
			}
#endif
			for (; col < cols; col++) {
				const uint16 *p = s + (size_t) col * 3;
				dR[col] = scale * (real32) p[0];
				dG[col] = scale * (real32) p[1];
				dB[col] = scale * (real32) p[2];
			}
			sPtr += sRowStep;
			dPtr += dRowStep;
		}
		return;
	}
	if (planes == 1 && sColStep == 1 && dColStep == 1) {
#if defined(__aarch64__) || defined(__ARM_NEON)
		const float32x4_t vScale = vdupq_n_f32(scale);
#endif
		for (uint32 row = 0; row < rows; row++) {
			uint32 col = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
			for (; col + 8 <= cols; col += 8) {
				const uint16x8_t v = vld1q_u16(sPtr + col);
				vst1q_f32(dPtr + col,     vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(v))),  vScale));
				vst1q_f32(dPtr + col + 4, vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(v))), vScale));
			}
#endif
			for (; col < cols; col++) {
				dPtr[col] = scale * (real32) sPtr[col];
			}
			sPtr += sRowStep;
			dPtr += dRowStep;
		}
		return;
	}
	RefCopyArea16_R32(sPtr, dPtr, rows, cols, planes,
					  sRowStep, sColStep, sPlaneStep,
					  dRowStep, dColStep, dPlaneStep, pixelRange);
}

void FilmBaselineABCtoRGBDisjoint(const real32 *__restrict sPtrA,
								  const real32 *__restrict sPtrB,
								  const real32 *__restrict sPtrC,
								  real32 *__restrict dPtrR,
								  real32 *__restrict dPtrG,
								  real32 *__restrict dPtrB,
								  uint32 count,
								  real32 clipA, real32 clipB, real32 clipC,
								  real32 m00, real32 m01, real32 m02,
								  real32 m10, real32 m11, real32 m12,
								  real32 m20, real32 m21, real32 m22) {
	uint32 col = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
	const float32x4_t vClipA = vdupq_n_f32(clipA);
	const float32x4_t vClipB = vdupq_n_f32(clipB);
	const float32x4_t vClipC = vdupq_n_f32(clipC);
	const float32x4_t vM00 = vdupq_n_f32(m00), vM01 = vdupq_n_f32(m01), vM02 = vdupq_n_f32(m02);
	const float32x4_t vM10 = vdupq_n_f32(m10), vM11 = vdupq_n_f32(m11), vM12 = vdupq_n_f32(m12);
	const float32x4_t vM20 = vdupq_n_f32(m20), vM21 = vdupq_n_f32(m21), vM22 = vdupq_n_f32(m22);
	const float32x4_t vZero = vdupq_n_f32(0.0f);
	const float32x4_t vOne = vdupq_n_f32(1.0f);
	for (; col + 4 <= count; col += 4) {
		const float32x4_t a = NeonMinExact(vld1q_f32(sPtrA + col), vClipA);
		const float32x4_t b = NeonMinExact(vld1q_f32(sPtrB + col), vClipB);
		const float32x4_t c = NeonMinExact(vld1q_f32(sPtrC + col), vClipC);
		// Explicit mul+add (no FMA) to match IEEE-754 non-contracted evaluation bit-for-bit.
		const float32x4_t r = vaddq_f32(vaddq_f32(vmulq_f32(vM00, a), vmulq_f32(vM01, b)), vmulq_f32(vM02, c));
		const float32x4_t g = vaddq_f32(vaddq_f32(vmulq_f32(vM10, a), vmulq_f32(vM11, b)), vmulq_f32(vM12, c));
		const float32x4_t bl = vaddq_f32(vaddq_f32(vmulq_f32(vM20, a), vmulq_f32(vM21, b)), vmulq_f32(vM22, c));
		vst1q_f32(dPtrR + col, NeonPin01Exact(r, vZero, vOne));
		vst1q_f32(dPtrG + col, NeonPin01Exact(g, vZero, vOne));
		vst1q_f32(dPtrB + col, NeonPin01Exact(bl, vZero, vOne));
	}
#endif
	for (; col < count; col++) {
		const real32 A = Min_real32(sPtrA[col], clipA);
		const real32 B = Min_real32(sPtrB[col], clipB);
		const real32 C = Min_real32(sPtrC[col], clipC);
		dPtrR[col] = Pin_real32(0.0f, (m00 * A + m01 * B) + m02 * C, 1.0f);
		dPtrG[col] = Pin_real32(0.0f, (m10 * A + m11 * B) + m12 * C, 1.0f);
		dPtrB[col] = Pin_real32(0.0f, (m20 * A + m21 * B) + m22 * C, 1.0f);
	}
}

void FilmBaselineABCtoRGB(const real32 *sPtrA, const real32 *sPtrB, const real32 *sPtrC,
						  real32 *dPtrR, real32 *dPtrG, real32 *dPtrB,
						  uint32 count, const dng_vector &cameraWhite, const dng_matrix &cameraToRGB) {
	if (count == 0) return;
	if (!Disjoint3To3(sPtrA, sPtrB, sPtrC, dPtrR, dPtrG, dPtrB, count)) {
		RefBaselineABCtoRGB(sPtrA, sPtrB, sPtrC, dPtrR, dPtrG, dPtrB, count, cameraWhite, cameraToRGB);
		return;
	}
	FilmBaselineABCtoRGBDisjoint(
		sPtrA, sPtrB, sPtrC, dPtrR, dPtrG, dPtrB, count,
		(real32) cameraWhite[0], (real32) cameraWhite[1], (real32) cameraWhite[2],
		(real32) cameraToRGB[0][0], (real32) cameraToRGB[0][1], (real32) cameraToRGB[0][2],
		(real32) cameraToRGB[1][0], (real32) cameraToRGB[1][1], (real32) cameraToRGB[1][2],
		(real32) cameraToRGB[2][0], (real32) cameraToRGB[2][1], (real32) cameraToRGB[2][2]);
}

void FilmBaselineRGBtoRGBDisjoint(const real32 *__restrict sPtrR,
								  const real32 *__restrict sPtrG,
								  const real32 *__restrict sPtrB,
								  real32 *__restrict dPtrR,
								  real32 *__restrict dPtrG,
								  real32 *__restrict dPtrB,
								  uint32 count, bool supportOverrange,
								  real32 m00, real32 m01, real32 m02,
								  real32 m10, real32 m11, real32 m12,
								  real32 m20, real32 m21, real32 m22) {
	uint32 col = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
	const float32x4_t vM00 = vdupq_n_f32(m00), vM01 = vdupq_n_f32(m01), vM02 = vdupq_n_f32(m02);
	const float32x4_t vM10 = vdupq_n_f32(m10), vM11 = vdupq_n_f32(m11), vM12 = vdupq_n_f32(m12);
	const float32x4_t vM20 = vdupq_n_f32(m20), vM21 = vdupq_n_f32(m21), vM22 = vdupq_n_f32(m22);
	const float32x4_t vZero = vdupq_n_f32(0.0f);
	const float32x4_t vOne = vdupq_n_f32(1.0f);
	if (supportOverrange) {
		for (; col + 4 <= count; col += 4) {
			const float32x4_t r0 = vld1q_f32(sPtrR + col);
			const float32x4_t g0 = vld1q_f32(sPtrG + col);
			const float32x4_t b0 = vld1q_f32(sPtrB + col);
			vst1q_f32(dPtrR + col, vaddq_f32(vaddq_f32(vmulq_f32(vM00, r0), vmulq_f32(vM01, g0)), vmulq_f32(vM02, b0)));
			vst1q_f32(dPtrG + col, vaddq_f32(vaddq_f32(vmulq_f32(vM10, r0), vmulq_f32(vM11, g0)), vmulq_f32(vM12, b0)));
			vst1q_f32(dPtrB + col, vaddq_f32(vaddq_f32(vmulq_f32(vM20, r0), vmulq_f32(vM21, g0)), vmulq_f32(vM22, b0)));
		}
	} else {
		for (; col + 4 <= count; col += 4) {
			const float32x4_t r0 = vld1q_f32(sPtrR + col);
			const float32x4_t g0 = vld1q_f32(sPtrG + col);
			const float32x4_t b0 = vld1q_f32(sPtrB + col);
			const float32x4_t r = vaddq_f32(vaddq_f32(vmulq_f32(vM00, r0), vmulq_f32(vM01, g0)), vmulq_f32(vM02, b0));
			const float32x4_t g = vaddq_f32(vaddq_f32(vmulq_f32(vM10, r0), vmulq_f32(vM11, g0)), vmulq_f32(vM12, b0));
			const float32x4_t b = vaddq_f32(vaddq_f32(vmulq_f32(vM20, r0), vmulq_f32(vM21, g0)), vmulq_f32(vM22, b0));
			vst1q_f32(dPtrR + col, NeonPin01Exact(r, vZero, vOne));
			vst1q_f32(dPtrG + col, NeonPin01Exact(g, vZero, vOne));
			vst1q_f32(dPtrB + col, NeonPin01Exact(b, vZero, vOne));
		}
	}
#endif
	if (supportOverrange) {
		for (; col < count; col++) {
			const real32 R = sPtrR[col], G = sPtrG[col], B = sPtrB[col];
			dPtrR[col] = (m00 * R + m01 * G) + m02 * B;
			dPtrG[col] = (m10 * R + m11 * G) + m12 * B;
			dPtrB[col] = (m20 * R + m21 * G) + m22 * B;
		}
	} else {
		for (; col < count; col++) {
			const real32 R = sPtrR[col], G = sPtrG[col], B = sPtrB[col];
			dPtrR[col] = Pin_real32(0.0f, (m00 * R + m01 * G) + m02 * B, 1.0f);
			dPtrG[col] = Pin_real32(0.0f, (m10 * R + m11 * G) + m12 * B, 1.0f);
			dPtrB[col] = Pin_real32(0.0f, (m20 * R + m21 * G) + m22 * B, 1.0f);
		}
	}
}

void FilmBaselineRGBtoRGB(const real32 *sPtrR, const real32 *sPtrG, const real32 *sPtrB,
						  real32 *dPtrR, real32 *dPtrG, real32 *dPtrB,
						  uint32 count, const dng_matrix &matrix, const bool supportOverrange) {
	if (count == 0) return;
	if (!Disjoint3To3(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count)) {
		RefBaselineRGBtoRGB(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, matrix, supportOverrange);
		return;
	}
	FilmBaselineRGBtoRGBDisjoint(
		sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, supportOverrange,
		(real32) matrix[0][0], (real32) matrix[0][1], (real32) matrix[0][2],
		(real32) matrix[1][0], (real32) matrix[1][1], (real32) matrix[1][2],
		(real32) matrix[2][0], (real32) matrix[2][1], (real32) matrix[2][2]);
}

#if defined(__aarch64__)
// Four independent SDK UnsafeInterpolate calls. Gather adjacent pairs to
// avoid eight scattered loads. The SDK allocates the endpoint + 1 sentinel.
// No reciprocal approximation or multiply-add contraction is permitted.
inline float32x4_t FilmLookup4(const dng_1d_table &table, float32x4_t pinned) {
	const float32x4_t y = vmulq_n_f32(pinned, (real32) table.Count());
	const int32x4_t indices = vcvtq_s32_f32(y);
	const float32x4_t f = vsubq_f32(y, vcvtq_f32_s32(indices));
	const real32 *data = table.Table();
	const float32x4x2_t pair = vuzpq_f32(
		vcombine_f32(vld1_f32(data + vgetq_lane_s32(indices, 0)), vld1_f32(data + vgetq_lane_s32(indices, 1))),
		vcombine_f32(vld1_f32(data + vgetq_lane_s32(indices, 2)), vld1_f32(data + vgetq_lane_s32(indices, 3))));
	return vaddq_f32(vmulq_f32(pair.val[0], vsubq_f32(vdupq_n_f32(1.0f), f)), vmulq_f32(pair.val[1], f));
}
#endif

void FilmBaseline1DTable(const real32 *sPtr, real32 *dPtr, uint32 count, const dng_1d_table &table) {
	if (!table.Table() || table.Count() == 0) {
		RefBaseline1DTable(sPtr, dPtr, count, table);
		return;
	}
	uint32 col = 0;
#if defined(__aarch64__)
	if (sPtr == dPtr || !RangesOverlap(sPtr, dPtr, (size_t) count * sizeof(real32))) {
		for (; count - col >= 4; col += 4) {
			const auto x = NeonPin01Exact(vld1q_f32(sPtr + col), vdupq_n_f32(0), vdupq_n_f32(1));
			vst1q_f32(dPtr + col, FilmLookup4(table, x));
		}
	}
#endif
	for (; col < count; col++) {
		// Pin_real32 clamps every float (including NaN -> 1.0f, ±Inf -> 0/1) into [0, 1],
		// eliminating the per-pixel throwing range check inside dng_1d_table::Interpolate.
		dPtr[col] = table.UnsafeInterpolate(Pin_real32(sPtr[col]));
	}
}

void FilmBaselineRGBTone(const real32 *sPtrR, const real32 *sPtrG, const real32 *sPtrB,
						 real32 *dPtrR, real32 *dPtrG, real32 *dPtrB,
						 uint32 count, const dng_1d_table &table) {
	if (!table.Table() || table.Count() == 0) {
		RefBaselineRGBTone(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, table);
		return;
	}
	uint32 col = 0;
#if defined(__aarch64__)
	const size_t bytes = (size_t) count * sizeof(real32);
	const bool inPlace = sPtrR == dPtrR && sPtrG == dPtrG && sPtrB == dPtrB &&
		!RangesOverlap(dPtrR, dPtrG, bytes) && !RangesOverlap(dPtrR, dPtrB, bytes) &&
		!RangesOverlap(dPtrG, dPtrB, bytes);
	if (inPlace || Disjoint3To3(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count)) {
		const auto zero = vdupq_n_f32(0), one = vdupq_n_f32(1);
		for (; count - col >= 4; col += 4) {
			const auto r = NeonPin01Exact(vld1q_f32(sPtrR + col), zero, one);
			const auto g = NeonPin01Exact(vld1q_f32(sPtrG + col), zero, one);
			const auto b = NeonPin01Exact(vld1q_f32(sPtrB + col), zero, one);
			const auto rHi = vandq_u32(vcgeq_f32(r, g), vcgeq_f32(r, b));
			const auto gHi = vbicq_u32(vcgeq_f32(g, b), rHi);
			const auto bLo = vandq_u32(vcleq_f32(b, g), vcleq_f32(b, r));
			const auto gLo = vbicq_u32(vcleq_f32(g, r), bLo);
			const auto rLo = vmvnq_u32(vorrq_u32(bLo, gLo));
			const auto hi = vbslq_f32(rHi, r, vbslq_f32(gHi, g, b));
			const auto lo = vbslq_f32(bLo, b, vbslq_f32(gLo, g, r));
			const auto mid = vbslq_f32(vorrq_u32(rHi, rLo), vbslq_f32(vorrq_u32(gHi, gLo), b, g), r);
			const auto hiT = FilmLookup4(table, hi), loT = FilmLookup4(table, lo);
			const auto denom = vsubq_f32(hi, lo);
			const auto positive = vcgtq_f32(denom, zero);
			const auto numer = vmulq_f32(vsubq_f32(hiT, loT), vsubq_f32(mid, lo));
			const auto midT = vbslq_f32(positive,
				vaddq_f32(loT, vdivq_f32(numer, vbslq_f32(positive, denom, one))), loT);
			vst1q_f32(dPtrR + col, vbslq_f32(rHi, hiT, vbslq_f32(rLo, loT, midT)));
			vst1q_f32(dPtrG + col, vbslq_f32(gHi, hiT, vbslq_f32(gLo, loT, midT)));
			vst1q_f32(dPtrB + col, vbslq_f32(vorrq_u32(rHi, gHi), vbslq_f32(bLo, loT, midT), hiT));
		}
	}
#endif
	for (; col < count; col++) {
		const real32 r = Pin_real32(sPtrR[col]);
		const real32 g = Pin_real32(sPtrG[col]);
		const real32 b = Pin_real32(sPtrB[col]);

		// Branchless tie-breaking identical to RefBaselineRGBTone cases 1..7.
		const bool rIsHi = (r >= g) && (r >= b);
		const bool gIsHi = (!rIsHi) && (g >= b);
		const bool bIsLo = (b <= g) && (b <= r);
		const bool gIsLo = (!bIsLo) && (g <= r);
		const bool rIsLo = (!bIsLo) && (!gIsLo);
		const bool rIsMid = (!rIsHi) && (!rIsLo);
		const bool gIsMid = (!gIsHi) && (!gIsLo);

		const real32 hi = rIsHi ? r : (gIsHi ? g : b);
		const real32 lo = bIsLo ? b : (gIsLo ? g : r);
		const real32 mid = rIsMid ? r : (gIsMid ? g : b);

		const real32 hiT = table.UnsafeInterpolate(hi);
		const real32 loT = table.UnsafeInterpolate(lo);
		const real32 denom = hi - lo;
		const real32 midT = (denom > 0.0f) ? (loT + ((hiT - loT) * (mid - lo) / denom)) : loT;

		dPtrR[col] = rIsHi ? hiT : (rIsLo ? loT : midT);
		dPtrG[col] = gIsHi ? hiT : (gIsLo ? loT : midT);
		dPtrB[col] = (!rIsHi && !gIsHi) ? hiT : (bIsLo ? loT : midT);
	}
}

void FilmCopyAreaR32_16(const real32 *sPtr, uint16 *dPtr, uint32 rows, uint32 cols, uint32 planes,
						int32 sRowStep, int32 sColStep, int32 sPlaneStep,
						int32 dRowStep, int32 dColStep, int32 dPlaneStep, uint32 pixelRange) {
	if (rows == 0 || cols == 0 || planes == 0) return;
	const real32 scale = (real32) pixelRange;
#if defined(__aarch64__) || defined(__ARM_NEON)
		const float32x4_t vZero = vdupq_n_f32(0.0f);
		const float32x4_t vOne = vdupq_n_f32(1.0f);
		const float32x4_t vScale = vdupq_n_f32(scale);
		const float32x4_t vHalf = vdupq_n_f32(0.5f);
		auto pinToU16 = [&](float32x4_t x) -> uint16x4_t {
			// Exact Pin_Overrange: (0 < x <= 1) ? x : (x > 0.5 ? 1 : 0) (NaN -> 0).
			const float32x4_t lo = vbslq_f32(vcgtq_f32(x, vZero), x, vZero);
			const float32x4_t cl = vbslq_f32(vcgtq_f32(lo, vOne), vOne, lo);
			return vmovn_u32(vcvtq_u32_f32(vaddq_f32(vmulq_f32(cl, vScale), vHalf)));
		};
#endif
	if (planes == 3 && sColStep == 1 && dColStep == 3 && dPlaneStep == 1) {
		for (uint32 row = 0; row < rows; row++) {
			const real32 *sR = sPtr;
			const real32 *sG = sR + sPlaneStep;
			const real32 *sB = sG + sPlaneStep;
			uint16 *d = dPtr;
			uint32 col = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
			for (; col + 8 <= cols; col += 8) {
				uint16x8x3_t out;
				out.val[0] = vcombine_u16(pinToU16(vld1q_f32(sR + col)), pinToU16(vld1q_f32(sR + col + 4)));
				out.val[1] = vcombine_u16(pinToU16(vld1q_f32(sG + col)), pinToU16(vld1q_f32(sG + col + 4)));
				out.val[2] = vcombine_u16(pinToU16(vld1q_f32(sB + col)), pinToU16(vld1q_f32(sB + col + 4)));
				vst3q_u16(d + (size_t) col * 3, out);
			}
#endif
			for (; col < cols; col++) {
				uint16 *p = d + (size_t) col * 3;
				p[0] = (uint16) (Pin_Overrange(sR[col]) * scale + 0.5f);
				p[1] = (uint16) (Pin_Overrange(sG[col]) * scale + 0.5f);
				p[2] = (uint16) (Pin_Overrange(sB[col]) * scale + 0.5f);
			}
			sPtr += sRowStep;
			dPtr += dRowStep;
		}
		return;
	}
	if (planes == 1 && sColStep == 1 && dColStep == 1) {
		for (uint32 row = 0; row < rows; row++) {
			uint32 col = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
			for (; cols - col >= 8; col += 8) {
				vst1q_u16(dPtr + col, vcombine_u16(pinToU16(vld1q_f32(sPtr + col)), pinToU16(vld1q_f32(sPtr + col + 4))));
			}
#endif
			for (; col < cols; col++) {
				dPtr[col] = (uint16) (Pin_Overrange(sPtr[col]) * scale + 0.5f);
			}
			sPtr += sRowStep;
			dPtr += dRowStep;
		}
		return;
	}
	RefCopyAreaR32_16(sPtr, dPtr, rows, cols, planes,
					  sRowStep, sColStep, sPlaneStep,
					  dRowStep, dColStep, dPlaneStep, pixelRange);
}

// The SDK invokes its gain-map callback once per row. Cache coordinates
// only, never pointers or sample values. Bounded per worker even when
// successive images have unrelated sizes, profiles and gain-map geometry.
struct GainColumns {
	struct Entry { int32 lo, hi; real32 fraction; };
	static constexpr uint32 kCapacity = 2048;
	Entry entries[kCapacity];
	uint32 count;
	int32 start, origin, limit;
	real32 width, mapOrigin, spacing;
};
thread_local GainColumns gGainColumns{};

#if defined(__aarch64__)
#include "render_neon.h"
#include "warp_neon.h"
#include "vignette_neon.h"
#endif

template <bool HasGamma, bool SupportOverrange>
void FilmBaselineProfileGainTableMapImpl(const real32 *rSrcPtr, const real32 *gSrcPtr, const real32 *bSrcPtr,
										 real32 *rDstPtr, real32 *gDstPtr, real32 *bDstPtr,
										 uint32 cols, int32 top, int32 left, const dng_rect &imageArea,
										 real32 exposureWeightGain, const dng_gain_table_map &gainTableMap) {
	const real32 *miw = gainTableMap.MapInputWeights();
	const real32 miw0 = miw[0], miw1 = miw[1], miw2 = miw[2], miw3 = miw[3], miw4 = miw[4];
	const dng_point &points = gainTableMap.Points();
	const dng_point_real64 &spacing = gainTableMap.Spacing();
	const dng_point_real64 &origin = gainTableMap.Origin();
	const real32 mapOriginH32 = (real32) origin.h;
	const real32 mapOriginV32 = (real32) origin.v;
	const real32 mapSpacingH32 = (real32) spacing.h;
	const real32 mapSpacingV32 = (real32) spacing.v;
	const real32 xLimitHi = points.h - 1.0f;
	const real32 yLimitHi = points.v - 1.0f;
	const int32 xPixelLimit = points.h - 1;
	const int32 yPixelLimit = points.v - 1;
	const int32 tableSize = (int32) gainTableMap.NumTablePoints();
	const int32 tableLimit = tableSize - 1;
	const real32 gamma = gainTableMap.Gamma();
	const real32 imgW = (real32) imageArea.W();
	const real32 imgH = (real32) imageArea.H();

	// Hoist row-invariant vertical coordinates and table row pointers outside the column loop.
	const real32 y = top + 0.5f;
	const real32 v_image = (y - imageArea.t) / imgH;
	const real32 y_map = Pin_real32(0.0f, (v_image - mapOriginV32) / mapSpacingV32, yLimitHi);
	const int32 y0 = Pin_int32(0, (int32) y_map, yPixelLimit);
	const int32 y1 = Min_int32(y0 + 1, yPixelLimit);
	const real32 yf = y_map - (real32) y0;

	const real32 *base = gainTableMap.Block()->Buffer_real32();
	const size_t rowStep = gainTableMap.RowStep();
	const size_t colStep = gainTableMap.ColStep();
	const real32 *row0 = base + (size_t) y0 * rowStep;
	const real32 *row1 = base + (size_t) y1 * rowStep;

	auto column = [&](real32 x) {
		const real32 u_image = (x - imageArea.l) / imgW;
		const real32 x_map = Pin_real32(0.0f, (u_image - mapOriginH32) / mapSpacingH32, xLimitHi);
		const int32 x0 = Pin_int32(0, (int32) x_map, xPixelLimit);
		const int32 x1 = Min_int32(x0 + 1, xPixelLimit);
		return GainColumns::Entry{x0, x1, x_map - (real32) x0};
	};
	auto &cache = gGainColumns;
	const bool useCache = cols <= GainColumns::kCapacity;
	if (useCache && (cache.count != cols || cache.start != left || cache.origin != imageArea.l ||
		cache.limit != xPixelLimit || cache.width != imgW ||
		std::memcmp(&cache.mapOrigin, &mapOriginH32, sizeof(real32)) != 0 ||
		std::memcmp(&cache.spacing, &mapSpacingH32, sizeof(real32)) != 0)) {
		real32 x = left + 0.5f;
		for (uint32 i = 0; i < cols; i++, x += 1.0f) cache.entries[i] = column(x);
		cache.count = cols;
		cache.start = left;
		cache.origin = imageArea.l;
		cache.limit = xPixelLimit;
		cache.width = imgW;
		cache.mapOrigin = mapOriginH32;
		cache.spacing = mapSpacingH32;
	}
	real32 x = left + 0.5f;
	uint32 col = 0;
#if defined(__aarch64__)
	if (useCache) {
		for (; cols - col >= 4; col += 4) {
			film_neon::gain4<HasGamma, SupportOverrange>(
				vld1q_f32(rSrcPtr + col), vld1q_f32(gSrcPtr + col), vld1q_f32(bSrcPtr + col),
				rDstPtr + col, gDstPtr + col, bDstPtr + col, miw, exposureWeightGain, gamma,
				cache.entries + col, row0, row1, yf, colStep, tableSize);
		}
	}
#endif
	for (; col < cols; col++) {
		const auto [x0, x1, xf] = useCache ? cache.entries[col] : column(x);
		real32 r = rSrcPtr[col];
		real32 g = gSrcPtr[col];
		real32 b = bSrcPtr[col];

		const real32 minValue = Min_real32(r, Min_real32(g, b));
		const real32 maxValue = Max_real32(r, Max_real32(g, b));

		real32 weight = ((miw0 * r) + (miw1 * g) + (miw2 * b) + (miw3 * minValue) + (miw4 * maxValue));
		weight = weight * exposureWeightGain;
		weight = std::isfinite(weight) ? Pin_real32(0.0f, weight, 1.0f) : 0.0f;
		if constexpr (HasGamma) {
			weight = powf(weight, gamma);
		}

		const real32 weightScaled = weight * tableSize;
		const int32 w0 = Pin_int32(0, (int32) weightScaled, tableLimit);
		const int32 w1 = Min_int32(w0 + 1, tableLimit);
		const real32 wf = weightScaled - (real32) w0;

		const real32 *p00 = row0 + (size_t) x0 * colStep;
		const real32 *p01 = row0 + (size_t) x1 * colStep;
		const real32 *p10 = row1 + (size_t) x0 * colStep;
		const real32 *p11 = row1 + (size_t) x1 * colStep;

		const real32 gain00_ = Lerp_real32(p00[w0], p00[w1], wf);
		const real32 gain01_ = Lerp_real32(p01[w0], p01[w1], wf);
		const real32 gain10_ = Lerp_real32(p10[w0], p10[w1], wf);
		const real32 gain11_ = Lerp_real32(p11[w0], p11[w1], wf);

		const real32 gain0__ = Lerp_real32(gain00_, gain01_, xf);
		const real32 gain1__ = Lerp_real32(gain10_, gain11_, xf);
		const real32 gain = Lerp_real32(gain0__, gain1__, yf);

		r *= gain;
		g *= gain;
		b *= gain;
		if constexpr (!SupportOverrange) {
			r = Pin_real32(0.0f, r, 1.0f);
			g = Pin_real32(0.0f, g, 1.0f);
			b = Pin_real32(0.0f, b, 1.0f);
		}
		rDstPtr[col] = r;
		gDstPtr[col] = g;
		bDstPtr[col] = b;
		x += 1.0f;
	}
}

void FilmBaselineProfileGainTableMap(const real32 *rSrcPtr, const real32 *gSrcPtr, const real32 *bSrcPtr,
									 real32 *rDstPtr, real32 *gDstPtr, real32 *bDstPtr,
									 const uint32 cols, const int32 top, const int32 left,
									 const dng_rect &imageArea, const real32 exposureWeightGain,
									 const dng_gain_table_map &gainTableMap, const bool supportOverrange) {
	const dng_point &points = gainTableMap.Points();
	if (cols == 0) return;
	if (!gainTableMap.Block() || points.v <= 0 || points.h <= 0 ||
		points.v > (1 << 24) || points.h > (1 << 24) ||
		gainTableMap.NumTablePoints() == 0 || imageArea.W() == 0 || imageArea.H() == 0) {
		RefBaselineProfileGainTableMap(rSrcPtr, gSrcPtr, bSrcPtr, rDstPtr, gDstPtr, bDstPtr,
									   cols, top, left, imageArea, exposureWeightGain,
									   gainTableMap, supportOverrange);
		return;
	}
	const bool hasGamma = (gainTableMap.Gamma() != 1.0f);
	if (hasGamma) {
		if (supportOverrange) {
			FilmBaselineProfileGainTableMapImpl<true, true>(
				rSrcPtr, gSrcPtr, bSrcPtr, rDstPtr, gDstPtr, bDstPtr,
				cols, top, left, imageArea, exposureWeightGain, gainTableMap);
		} else {
			FilmBaselineProfileGainTableMapImpl<true, false>(
				rSrcPtr, gSrcPtr, bSrcPtr, rDstPtr, gDstPtr, bDstPtr,
				cols, top, left, imageArea, exposureWeightGain, gainTableMap);
		}
	} else {
		if (supportOverrange) {
			FilmBaselineProfileGainTableMapImpl<false, true>(
				rSrcPtr, gSrcPtr, bSrcPtr, rDstPtr, gDstPtr, bDstPtr,
				cols, top, left, imageArea, exposureWeightGain, gainTableMap);
		} else {
			FilmBaselineProfileGainTableMapImpl<false, false>(
				rSrcPtr, gSrcPtr, bSrcPtr, rDstPtr, gDstPtr, bDstPtr,
				cols, top, left, imageArea, exposureWeightGain, gainTableMap);
		}
	}
}

// For a finite hue within one turn of the nominal sector range the
// remainder is exact (Sterbenz for [6, 12)). Preserve the sector-6 case
// when a tiny negative hue rounds up to 6. Fall back for larger offsets.
inline void FilmHsvToRgb(real32 h, real32 s, real32 v, real32 &r, real32 &g, real32 &b) {
	if (!(s > 0.0f)) {
		r = g = b = v;
		return;
	}
	if (!(h > -6.0f && h < 12.0f)) {
		DNG_HSVtoRGB(h, s, v, r, g, b);
		return;
	}
	if (h < 0.0f) h += 6.0f;
	else if (h >= 6.0f) h -= 6.0f;
	const int32 sector = (int32) h;
	const real32 fraction = h - (real32) sector;
	const real32 low = v * (1.0f - s);
	const real32 middle = v * (1.0f - s * ((sector & 1) ? fraction : (1.0f - fraction)));
	switch (sector) {
		case 1: r = middle; g = v; b = low; break;
		case 2: r = low; g = v; b = middle; break;
		case 3: r = low; g = middle; b = v; break;
		case 4: r = middle; g = low; b = v; break;
		case 5: r = v; g = low; b = middle; break;
		default: r = v; g = middle; b = low; break;
	}
}

template <bool Is25D, bool SupportOverrange, bool HasTable>
void FilmBaselineHueSatMapImpl(const real32 *sPtrR, const real32 *sPtrG, const real32 *sPtrB,
							   real32 *dPtrR, real32 *dPtrG, real32 *dPtrB,
							   uint32 count, const dng_hue_sat_map &lut,
							   const dng_1d_table *encodeTable, const dng_1d_table *decodeTable) {
	uint32 hueDivisions, satDivisions, valDivisions;
	lut.GetDivisions(hueDivisions, satDivisions, valDivisions);
	const real32 hScale = (hueDivisions < 2) ? 0.0f : (hueDivisions * (1.0f / 6.0f));
	const real32 sScale = (real32) ((int32) satDivisions - 1);
	const real32 vScale = (real32) ((int32) valDivisions - 1);
	const int32 maxHueIndex0 = (int32) hueDivisions - 1;
	const int32 maxSatIndex0 = (int32) satDivisions - 2;
	const int32 maxValIndex0 = (int32) valDivisions - 2;
	const dng_hue_sat_map::HSBModify *tableBase = lut.GetConstDeltas();
	const int32 hueStep = (int32) satDivisions;
	const int32 valStep = (int32) hueDivisions * hueStep;

	uint32 j = 0;
#if defined(__aarch64__)
	if (satDivisions >= 2 && hueDivisions > 0 && tableBase &&
		(uint64_t) hueDivisions * satDivisions <= INT32_MAX / std::max(1u, valDivisions)) {
		for (; count - j >= 4; j += 4) {
			if (!film_neon::hue4<Is25D, SupportOverrange, HasTable>(
				vld1q_f32(sPtrR + j), vld1q_f32(sPtrG + j), vld1q_f32(sPtrB + j),
				dPtrR + j, dPtrG + j, dPtrB + j, tableBase, hueDivisions, satDivisions,
				valDivisions, encodeTable, decodeTable)) break;
		}
	}
#endif
	for (; j < count; j++) {
		real32 r = sPtrR[j], g = sPtrG[j], b = sPtrB[j];
		if constexpr (SupportOverrange) {
			r = Max_real32(r, 0.0f);
			g = Max_real32(g, 0.0f);
			b = Max_real32(b, 0.0f);
			if constexpr (!Is25D) {
				r = EncodeOverrange(r);
				g = EncodeOverrange(g);
				b = EncodeOverrange(b);
			}
		}
		real32 h, s, v;
		DNG_RGBtoHSV(r, g, b, h, s, v);
		real32 vEncoded = v;
		real32 hueShift, satScale, valScale;

		if constexpr (Is25D) {
			const real32 hScaled = h * hScale;
			const real32 sScaled = s * sScale;
			int32 hIndex0 = Pin_int32(0, (int32) hScaled, maxHueIndex0);
			const int32 sIndex0 = Pin_int32(0, (int32) sScaled, maxSatIndex0);
			int32 hIndex1 = hIndex0 + 1;
			if (hIndex0 >= maxHueIndex0) {
				hIndex0 = maxHueIndex0;
				hIndex1 = 0;
			}
			const real32 hFract1 = hScaled - (real32) hIndex0;
			const real32 sFract1 = sScaled - (real32) sIndex0;
			const real32 hFract0 = 1.0f - hFract1;
			const real32 sFract0 = 1.0f - sFract1;
			const auto *e00 = tableBase + hIndex0 * hueStep + sIndex0;
			const auto *e01 = e00 + (hIndex1 - hIndex0) * hueStep;
			const real32 hs0 = hFract0 * e00->fHueShift + hFract1 * e01->fHueShift;
			const real32 ss0 = hFract0 * e00->fSatScale + hFract1 * e01->fSatScale;
			const real32 vs0 = hFract0 * e00->fValScale + hFract1 * e01->fValScale;
			e00++;
			e01++;
			const real32 hs1 = hFract0 * e00->fHueShift + hFract1 * e01->fHueShift;
			const real32 ss1 = hFract0 * e00->fSatScale + hFract1 * e01->fSatScale;
			const real32 vs1 = hFract0 * e00->fValScale + hFract1 * e01->fValScale;
			hueShift = sFract0 * hs0 + sFract1 * hs1;
			satScale = sFract0 * ss0 + sFract1 * ss1;
			valScale = sFract0 * vs0 + sFract1 * vs1;
		} else {
			if constexpr (HasTable) {
				vEncoded = encodeTable->UnsafeInterpolate(Pin_real32(v));
			}
			const real32 hScaled = h * hScale;
			const real32 sScaled = s * sScale;
			const real32 vScaled = vEncoded * vScale;
			int32 hIndex0 = Pin_int32(0, (int32) hScaled, maxHueIndex0);
			const int32 sIndex0 = Pin_int32(0, (int32) sScaled, maxSatIndex0);
			const int32 vIndex0 = Pin_int32(0, (int32) vScaled, maxValIndex0);
			int32 hIndex1 = hIndex0 + 1;
			if (hIndex0 >= maxHueIndex0) {
				hIndex0 = maxHueIndex0;
				hIndex1 = 0;
			}
			const real32 hFract1 = hScaled - (real32) hIndex0;
			const real32 sFract1 = sScaled - (real32) sIndex0;
			const real32 vFract1 = vScaled - (real32) vIndex0;
			const real32 hFract0 = 1.0f - hFract1;
			const real32 sFract0 = 1.0f - sFract1;
			const real32 vFract0 = 1.0f - vFract1;
			const auto *e00 = tableBase + vIndex0 * valStep + hIndex0 * hueStep + sIndex0;
			const auto *e01 = e00 + (hIndex1 - hIndex0) * hueStep;
			const auto *e10 = e00 + valStep;
			const auto *e11 = e01 + valStep;
			const real32 hs0 = vFract0 * (hFract0 * e00->fHueShift + hFract1 * e01->fHueShift) +
							   vFract1 * (hFract0 * e10->fHueShift + hFract1 * e11->fHueShift);
			const real32 ss0 = vFract0 * (hFract0 * e00->fSatScale + hFract1 * e01->fSatScale) +
							   vFract1 * (hFract0 * e10->fSatScale + hFract1 * e11->fSatScale);
			const real32 vs0 = vFract0 * (hFract0 * e00->fValScale + hFract1 * e01->fValScale) +
							   vFract1 * (hFract0 * e10->fValScale + hFract1 * e11->fValScale);
			e00++; e01++; e10++; e11++;
			const real32 hs1 = vFract0 * (hFract0 * e00->fHueShift + hFract1 * e01->fHueShift) +
							   vFract1 * (hFract0 * e10->fHueShift + hFract1 * e11->fHueShift);
			const real32 ss1 = vFract0 * (hFract0 * e00->fSatScale + hFract1 * e01->fSatScale) +
							   vFract1 * (hFract0 * e10->fSatScale + hFract1 * e11->fSatScale);
			const real32 vs1 = vFract0 * (hFract0 * e00->fValScale + hFract1 * e01->fValScale) +
							   vFract1 * (hFract0 * e10->fValScale + hFract1 * e11->fValScale);
			hueShift = sFract0 * hs0 + sFract1 * hs1;
			satScale = sFract0 * ss0 + sFract1 * ss1;
			valScale = sFract0 * vs0 + sFract1 * vs1;
		}

		hueShift *= (6.0f / 360.0f);
		h += hueShift;
		s = Min_real32(s * satScale, 1.0f);
		vEncoded = Pin_real32(vEncoded * valScale);
		if constexpr (HasTable) {
			v = decodeTable->UnsafeInterpolate(vEncoded);
		} else {
			v = vEncoded;
		}
		FilmHsvToRgb(h, s, v, r, g, b);
		if constexpr (SupportOverrange && !Is25D) {
			r = DecodeOverrange(r);
			g = DecodeOverrange(g);
			b = DecodeOverrange(b);
		}
		dPtrR[j] = r;
		dPtrG[j] = g;
		dPtrB[j] = b;
	}
}

void FilmBaselineHueSatMap(const real32 *sPtrR, const real32 *sPtrG, const real32 *sPtrB,
						   real32 *dPtrR, real32 *dPtrG, real32 *dPtrB,
						   uint32 count, const dng_hue_sat_map &lut,
						   const dng_1d_table *encodeTable, const dng_1d_table *decodeTable,
						   const bool supportOverrange) {
	if (count == 0) return;
	uint32 hueDiv, satDiv, valDiv;
	lut.GetDivisions(hueDiv, satDiv, valDiv);
	const bool is25D = valDiv < 2;
	const bool hasTable = encodeTable && encodeTable->Table() && decodeTable && decodeTable->Table();
	if (is25D) {
		if (!supportOverrange && !hasTable) {
			FilmBaselineHueSatMapImpl<true, false, false>(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, lut, encodeTable, decodeTable);
		} else if (!supportOverrange && hasTable) {
			FilmBaselineHueSatMapImpl<true, false, true>(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, lut, encodeTable, decodeTable);
		} else if (supportOverrange && !hasTable) {
			FilmBaselineHueSatMapImpl<true, true, false>(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, lut, encodeTable, decodeTable);
		} else {
			FilmBaselineHueSatMapImpl<true, true, true>(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, lut, encodeTable, decodeTable);
		}
	} else {
		if (!supportOverrange && !hasTable) {
			FilmBaselineHueSatMapImpl<false, false, false>(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, lut, encodeTable, decodeTable);
		} else if (!supportOverrange && hasTable) {
			FilmBaselineHueSatMapImpl<false, false, true>(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, lut, encodeTable, decodeTable);
		} else if (supportOverrange && !hasTable) {
			FilmBaselineHueSatMapImpl<false, true, false>(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, lut, encodeTable, decodeTable);
		} else {
			FilmBaselineHueSatMapImpl<false, true, true>(sPtrR, sPtrG, sPtrB, dPtrR, dPtrG, dPtrB, count, lut, encodeTable, decodeTable);
		}
	}
}

void InstallFastBottlenecks() {
#if defined(__aarch64__)
	gDNGSuite.VignetteMask16 = film_neon::vignetteMask;
	gDNGSuite.Vignette32 = film_neon::vignette;
#endif
	gDNGSuite.CopyArea16_R32 = FilmCopyArea16_R32;
	gDNGSuite.CopyAreaR32_16 = FilmCopyAreaR32_16;
	gDNGSuite.BaselineABCtoRGB = FilmBaselineABCtoRGB;
	gDNGSuite.BaselineRGBtoRGB = FilmBaselineRGBtoRGB;
	gDNGSuite.Baseline1DTable = FilmBaseline1DTable;
	gDNGSuite.BaselineRGBTone = FilmBaselineRGBTone;
	gDNGSuite.BaselineProfileGainTableMap = FilmBaselineProfileGainTableMap;
	gDNGSuite.BaselineHueSatMap = FilmBaselineHueSatMap;
}

void EnsureSdkInitialized() {
	std::call_once(gXmpInit, [] { dng_xmp_sdk::InitializeSDK(); });
	std::call_once(gSuiteInit, InstallFastBottlenecks);
}

void WriteAll(int fd, const uint8_t *data, size_t size, uint64_t offset, std::atomic<bool> *noSpaceOut = nullptr) {
	while (size > 0) {
		const ssize_t n = pwrite(fd, data, size, (off_t) offset);
		if (n < 0) {
			if (errno == EINTR) continue;
			if (errno == ENOSPC || errno == EDQUOT) {
				if (noSpaceOut) noSpaceOut->store(true, std::memory_order_relaxed);
				Throw_dng_error(dng_error_write_file, nullptr, "ENOSPC");
			}
			Throw_dng_error(dng_error_write_file, nullptr, "pwrite");
		}
		if (n == 0) Throw_dng_error(dng_error_write_file, nullptr, "short write");
		data += n;
		size -= (size_t) n;
		offset += (uint64_t) n;
	}
}

class CancelSniffer final : public dng_abort_sniffer {
public:
	explicit CancelSniffer(const uint8_t *flag) : fFlag(flag) {}
	bool ThreadSafe() const override { return true; }
	void SetFlag(const uint8_t *flag) { fFlag.store(flag, std::memory_order_release); }

protected:
	void Sniff() override {
		const uint8_t *flag = fFlag.load(std::memory_order_acquire);
		if (flag && __atomic_load_n(flag, __ATOMIC_RELAXED)) {
			ThrowUserCanceled();
		}
	}

private:
	std::atomic<const uint8_t *> fFlag;
};

class BudgetAllocator;

// Heap block whose size is accounted against the memory budget.
class CountedBlock final : public dng_memory_block {
public:
	CountedBlock(dng_memory_block *inner, std::atomic<uint64_t> &live, uint64_t bytes)
		: dng_memory_block(inner->LogicalSize()), fInner(inner), fLive(live), fBytes(bytes) {
		SetBuffer(fInner->Buffer());
	}
	~CountedBlock() override {
		delete fInner;
		fLive.fetch_sub(fBytes);
	}

private:
	dng_memory_block *fInner;
	std::atomic<uint64_t> &fLive;
	uint64_t fBytes;
};

// File-backed block: an unlinked, fully allocated cache file mapped shared, so
// dirty pages are reclaimable by the kernel instead of pinning anonymous RAM.
class SpillBlock final : public dng_memory_block {
public:
	SpillBlock(uint32 logicalSize, void *map, size_t mapBytes, std::atomic<uint64_t> &live)
		: dng_memory_block(logicalSize), fMap(map), fMapBytes(mapBytes), fLive(live) {
		SetBuffer(fMap);
	}
	~SpillBlock() override {
		munmap(fMap, fMapBytes);
		fLive.fetch_sub(fMapBytes);
	}
	static uint32 Physical(uint32 logical) {
		struct Probe : dng_memory_block {
			explicit Probe(uint32 n) : dng_memory_block(n) {}
			uint32 Size() { return PhysicalSize(); }
		};
		return Probe(logical).Size();
	}

private:
	void *fMap;
	size_t fMapBytes;
	std::atomic<uint64_t> &fLive;
};

class BudgetAllocator final : public dng_memory_allocator {
public:
	BudgetAllocator(std::string dir, uint64_t heapBudget, uint64_t diskBudget)
		: fDir(std::move(dir)), fHeapBudget(heapBudget), fDiskBudget(diskBudget) {}

	void Configure(std::string dir, uint64_t heapBudget, uint64_t diskBudget) {
		fDir = std::move(dir);
		fHeapBudget = heapBudget;
		fDiskBudget = diskBudget;
		fDiskFailed.store(false, std::memory_order_relaxed);
		fNoSpace.store(false, std::memory_order_relaxed);
	}

	uint64_t heapBudget() const { return fHeapBudget; }

	dng_memory_block *Allocate(uint32 size) override {
		const uint64_t bytes = size;
		if (bytes < kSpillThreshold) {
			return dng_memory_allocator::Allocate(size);
		}
		const uint64_t heap = fHeapLive.fetch_add(bytes) + bytes;
		if (heap <= fHeapBudget) {
			try {
				dng_memory_block *inner = dng_memory_allocator::Allocate(size);
				NotePeak(fHeapPeak, heap);
				return new CountedBlock(inner, fHeapLive, bytes);
			} catch (...) {
				fHeapLive.fetch_sub(bytes);
				throw;
			}
		}
		fHeapLive.fetch_sub(bytes);
		return Spill(size);
	}

	bool diskFailed() const { return fDiskFailed.load(); }
	bool noSpace() const { return fNoSpace.load(); }
	uint64_t heapPeak() const { return fHeapPeak.load(); }
	uint64_t diskPeak() const { return fDiskPeak.load(); }

private:
	static void NotePeak(std::atomic<uint64_t> &peak, uint64_t value) {
		uint64_t seen = peak.load();
		while (value > seen && !peak.compare_exchange_weak(seen, value)) {
		}
	}

	dng_memory_block *Spill(uint32 size) {
		const size_t mapBytes = SpillBlock::Physical(size);
		const uint64_t disk = fDiskLive.fetch_add(mapBytes) + mapBytes;
		if (disk > fDiskBudget) {
			fDiskLive.fetch_sub(mapBytes);
			fDiskFailed = true;
			ThrowMemoryFull("DNG working set exceeds disk budget");
		}
		int fd = -1;
#ifdef O_TMPFILE
		fd = open(fDir.c_str(), O_TMPFILE | O_RDWR | O_CLOEXEC, 0600);
#endif
		if (fd < 0) {
			std::string name = fDir + "/.film-dng-spill-XXXXXX";
			std::vector<char> path(name.begin(), name.end());
			path.push_back('\0');
			fd = mkstemp(path.data());
			if (fd >= 0) {
				unlink(path.data());
			}
		}
		if (fd < 0) {
			fDiskLive.fetch_sub(mapBytes);
			fDiskFailed = true;
			ThrowMemoryFull("cannot create DNG spill file");
		}
		// Reserve real blocks first: writing a sparse shared mapping on a full
		// disk would raise SIGBUS instead of a recoverable error.
		const int rc = posix_fallocate(fd, 0, (off_t) mapBytes);
		if (rc != 0) {
			close(fd);
			fDiskLive.fetch_sub(mapBytes);
			fDiskFailed = true;
			if (rc == ENOSPC || rc == EDQUOT) {
				fNoSpace = true;
			}
			ThrowMemoryFull("cannot reserve DNG spill file");
		}
		void *map = mmap(nullptr, mapBytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
		close(fd);
		if (map == MAP_FAILED) {
			fDiskLive.fetch_sub(mapBytes);
			ThrowMemoryFull("cannot map DNG spill file");
		}
		NotePeak(fDiskPeak, disk);
		return new SpillBlock(size, map, mapBytes, fDiskLive);
	}

	std::string fDir;
	uint64_t fHeapBudget;
	uint64_t fDiskBudget;
	std::atomic<uint64_t> fHeapLive{0};
	std::atomic<uint64_t> fDiskLive{0};
	std::atomic<uint64_t> fHeapPeak{0};
	std::atomic<uint64_t> fDiskPeak{0};
	std::atomic<bool> fDiskFailed{false};
	std::atomic<bool> fNoSpace{false};
};

// Zero-copy read-only mmap stream with automatic fallback to buffered dng_file_stream.
class MappedDngInput {
	struct MappedRegion {
		void *ptr = nullptr;
		size_t bytes = 0;

		MappedRegion() = default;
		MappedRegion(const MappedRegion &) = delete;
		MappedRegion &operator=(const MappedRegion &) = delete;
		~MappedRegion() { Reset(); }

		void Adopt(void *p, size_t n) {
			Reset();
			ptr = p;
			bytes = n;
		}
		void Reset() {
			if (ptr) {
				munmap(ptr, bytes);
				ptr = nullptr;
				bytes = 0;
			}
		}
	};

public:
	explicit MappedDngInput(const char *path) {
		int fd = open(path, O_RDONLY | O_CLOEXEC);
		if (fd >= 0) {
			struct stat st {};
			if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) &&
				st.st_size > 0 && (uint64_t) st.st_size <= std::numeric_limits<uint32_t>::max()) {
				const size_t bytes = (size_t) st.st_size;
				void *p = mmap(nullptr, bytes, PROT_READ, MAP_PRIVATE, fd, 0);
				if (p != MAP_FAILED) {
					close(fd);
					(void) madvise(p, bytes, MADV_SEQUENTIAL);
					fRegion.Adopt(p, bytes);
					fStream = std::make_unique<dng_stream>(fRegion.ptr, (uint32) bytes);
					return;
				}
			}
			close(fd);
		}
		fStream = std::make_unique<dng_file_stream>(path, dng_stream::kBigBufferSize);
	}

	MappedDngInput(const MappedDngInput &) = delete;
	MappedDngInput &operator=(const MappedDngInput &) = delete;
	~MappedDngInput() = default;

	dng_stream &Stream() { return *fStream; }

private:
	// Declared before fStream so fStream is always destroyed before munmap.
	MappedRegion fRegion;
	std::unique_ptr<dng_stream> fStream;
};

// In-place Stage 3 vignetting task matching dng_opcode_GainMap's black-pedestal
// handling: un-offset Stage3BlackLevel, multiply by Lensfun radial gain, re-offset.
class LensfunVignetteTask final : public dng_area_task {
public:
	LensfunVignetteTask(dng_image &image, const dng_negative &negative, const FilmLensfunHooks &hooks)
		: dng_area_task("LensfunVignetteTask"),
		  fImage(image),
		  fBounds(image.Bounds()),
		  fBlackLevel(negative.Stage3BlackLevel()),
		  fHooks(hooks) {
		fMaxTileSize = dng_point(64, 1024);
	}

	void Start(uint32 threadCount, const dng_rect & /* dstArea */, const dng_point &tileSize,
			   dng_memory_allocator *allocator, dng_abort_sniffer * /* sniffer */) override {
		const uint32 bufBytes = ComputeBufferSize(ttFloat, tileSize, fImage.Planes(), padSIMDBytes);
		for (uint32 i = 0; i < threadCount; i++) {
			fBuffer[i].Reset(allocator->Allocate(bufBytes));
			fGains[i].assign((size_t) tileSize.h, 1.0f);
		}
	}

	void Process(uint32 threadIndex, const dng_rect &tile, dng_abort_sniffer *sniffer) override {
		const uint32 planes = fImage.Planes();
		dng_pixel_buffer buffer(tile, 0, planes, ttFloat, pcPlanar, fBuffer[threadIndex]->Buffer());
		fImage.Get(buffer);

		const real32 blackOffset = fBlackLevel != 0 ? ((real32) fBlackLevel) / 65535.0f : 0.0f;
		const real32 blackScale = 1.0f - blackOffset;
		const real32 invBlackScale = blackScale > 0.0f ? 1.0f / blackScale : 0.0f;
		const uint32 cols = (uint32) tile.W();
		float *gains = fGains[threadIndex].data();

		for (int32 row = tile.t; row < tile.b; row++) {
			dng_abort_sniffer::SniffForAbort(sniffer);
			const int32_t rc = fHooks.vignette_row(
				fHooks.ctx, (uint32_t) (row - fBounds.t), (uint32_t) (tile.l - fBounds.l), cols, gains);
			if (rc != kOk) {
				if (rc == kCancelled) ThrowUserCanceled();
				throw CallbackError{rc};
			}
			for (uint32 plane = 0; plane < planes; plane++) {
				real32 *ptr = buffer.DirtyPixel_real32(row, tile.l, plane);
				if (fBlackLevel != 0) {
					for (uint32 c = 0; c < cols; c++) {
						real32 v = (ptr[c] - blackOffset) * invBlackScale;
						v = std::min<real32>(v * gains[c], 1.0f);
						ptr[c] = Pin_real32(v * blackScale + blackOffset);
					}
				} else {
					for (uint32 c = 0; c < cols; c++) {
						ptr[c] = Pin_real32(ptr[c] * gains[c]);
					}
				}
			}
		}
		fImage.Put(buffer);
	}

private:
	dng_image &fImage;
	dng_rect fBounds;
	uint16 fBlackLevel;
	const FilmLensfunHooks &fHooks;
	AutoPtr<dng_memory_block> fBuffer[kMaxMPThreads];
	std::vector<float> fGains[kMaxMPThreads];
};

// Stage 3 composite distortion + lateral CA resampling task using the SDK's
// 32x32-phase Catmull-Rom (A = -0.75) bicubic table over certified 128x32 tiles.
class LensfunWarpTask final : public dng_area_task {
public:
	LensfunWarpTask(const dng_image &srcImage, dng_image &dstImage,
					const dng_rect &cropArea, const FilmLensfunHooks &hooks)
		: dng_area_task("LensfunWarpTask"),
		  fSrcImage(srcImage),
		  fDstImage(dstImage),
		  fCropArea(cropArea),
		  fHooks(hooks) {
		fMinTaskArea = 32 * 128;
		fMaxTileSize = dng_point(32, 128);
	}

	void Initialize(dng_host &host) {
		fWeights.Initialize(dng_resample_bicubic::Get(), host.Allocator());
	}

	void Start(uint32 threadCount, const dng_rect & /* dstArea */, const dng_point &tileSize,
			   dng_memory_allocator *allocator, dng_abort_sniffer * /* sniffer */) override {
		fAllocator = allocator;
		const uint32 dstBytes = ComputeBufferSize(ttFloat, tileSize, 3, padSIMDBytes);
		for (uint32 i = 0; i < threadCount; i++) {
			fDstBuffer[i].Reset(allocator->Allocate(dstBytes));
			DoZeroBytes(fDstBuffer[i]->Buffer(), fDstBuffer[i]->LogicalSize());
			fCoords[i].assign((size_t) tileSize.v * (size_t) tileSize.h * 6, 0.0);
		}
	}

	void Process(uint32 threadIndex, const dng_rect &dstTile, dng_abort_sniffer *sniffer) override {
		const uint32 rows = (uint32) dstTile.H();
		const uint32 cols = (uint32) dstTile.W();
		double *coords = fCoords[threadIndex].data();
		const dng_rect srcBounds = fSrcImage.Bounds();
		const double minH = (double) srcBounds.l;
		const double maxH = (double) (srcBounds.r - 1);
		const double minV = (double) srcBounds.t;
		const double maxV = (double) (srcBounds.b - 1);

		int32 xMin = INT32_MAX;
		int32 xMax = INT32_MIN;
		int32 yMin = INT32_MAX;
		int32 yMax = INT32_MIN;

		for (uint32 r = 0; r < rows; r++) {
			dng_abort_sniffer::SniffForAbort(sniffer);
			double *rowCoords = coords + (size_t) r * cols * 6;
			const int32_t rc = fHooks.warp_row(
				fHooks.ctx,
				(uint32_t) (dstTile.t + (int32) r - fCropArea.t),
				(uint32_t) (dstTile.l - fCropArea.l),
				cols,
				rowCoords);
			if (rc != kOk) {
				if (rc == kCancelled) ThrowUserCanceled();
				throw CallbackError{rc};
			}
			for (uint32 i = 0; i < cols * 3; i++) {
				const double sx = std::clamp(rowCoords[i * 2 + 0] + minH, minH, maxH);
				const double sy = std::clamp(rowCoords[i * 2 + 1] + minV, minV, maxV);
				rowCoords[i * 2 + 0] = sx;
				rowCoords[i * 2 + 1] = sy;
				xMin = std::min(xMin, ConvertDoubleToInt32(std::floor(sx)));
				xMax = std::max(xMax, ConvertDoubleToInt32(std::ceil(sx)));
				yMin = std::min(yMin, ConvertDoubleToInt32(std::floor(sy)));
				yMax = std::max(yMax, ConvertDoubleToInt32(std::ceil(sy)));
			}
		}

		const int32 wCount = (int32) fWeights.Width();
		const int32 offset = fWeights.Offset();
		const dng_rect srcArea(
			SafeInt32Add(yMin, offset),
			SafeInt32Add(xMin, offset),
			SafeInt32Add(SafeInt32Add(yMax, offset), wCount + 1),
			SafeInt32Add(SafeInt32Add(xMax, offset), wCount + 1));

		const uint32 srcBytes = ComputeBufferSize(ttFloat, srcArea.Size(), 3, padSIMDBytes);
		// Certified Lensfun windows fit within 8 MiB (+ 4-tap border & SIMD row padding).
		if (srcBytes > 10 * kMiB) {
			ThrowMemoryFull("Lensfun source window exceeds certified tile cap");
		}
		if (!fSrcBuffer[threadIndex].Get() || fSrcBuffer[threadIndex]->LogicalSize() < srcBytes) {
			fSrcBuffer[threadIndex].Reset(fAllocator->Allocate(srcBytes));
			DoZeroBytes(fSrcBuffer[threadIndex]->Buffer(), fSrcBuffer[threadIndex]->LogicalSize());
		}

		dng_pixel_buffer srcBuffer(srcArea, 0, 3, ttFloat, pcPlanar, fSrcBuffer[threadIndex]->Buffer());
		fSrcImage.Get(srcBuffer, dng_image::edge_repeat);
		dng_pixel_buffer dstBuffer(dstTile, 0, 3, ttFloat, pcPlanar, fDstBuffer[threadIndex]->Buffer());

		const int32 srcRowStep = (int32) srcBuffer.RowStep();
		const int32 hMin = srcArea.l;
		const int32 hMax = srcArea.r - wCount;
		const int32 vMin = srcArea.t;
		const int32 vMax = srcArea.b - wCount;
		const real64 subsamples = (real64) kResampleSubsampleCount2D;
		const int32 maxPhase = (int32) kResampleSubsampleCount2D - 1;

		for (uint32 plane = 0; plane < 3; plane++) {
			real32 *dPtr = dstBuffer.DirtyPixel_real32(dstTile.t, dstTile.l, plane);
			for (uint32 r = 0; r < rows; r++) {
				const double *rowCoords = coords + (size_t) r * cols * 6;
				for (uint32 c = 0; c < cols; c++) {
					const double sx = rowCoords[(c * 3 + plane) * 2 + 0];
					const double sy = rowCoords[(c * 3 + plane) * 2 + 1];
					const int32 ix = ConvertDoubleToInt32(std::floor(sx));
					const int32 iy = ConvertDoubleToInt32(std::floor(sy));
					int32 fh = Pin_int32(0, ConvertDoubleToInt32((sx - (double) ix) * subsamples), maxPhase);
					int32 fv = Pin_int32(0, ConvertDoubleToInt32((sy - (double) iy) * subsamples), maxPhase);
					int32 tapH = ix + offset;
					int32 tapV = iy + offset;
					if (tapH < hMin) { tapH = hMin; fh = 0; }
					else if (tapH > hMax) { tapH = hMax; fh = 0; }
					if (tapV < vMin) { tapV = vMin; fv = 0; }
					else if (tapV > vMax) { tapV = vMax; fv = 0; }

					const real32 *w = fWeights.Weights32(dng_point(fv, fh));
					const real32 *s = srcBuffer.ConstPixel_real32(tapV, tapH, plane);
					real32 total = 0.0f;
					for (int32 i = 0; i < wCount; i++) {
						for (int32 j = 0; j < wCount; j++) {
							total += w[j] * s[j];
						}
						w += wCount;
						s += srcRowStep;
					}
					dPtr[c] = Pin_real32(total);
				}
				dPtr += dstBuffer.RowStep();
			}
		}

		fDstImage.Put(dstBuffer);
	}

private:
	const dng_image &fSrcImage;
	dng_image &fDstImage;
	dng_rect fCropArea;
	const FilmLensfunHooks &fHooks;
	dng_resample_weights_2d fWeights;
	dng_memory_allocator *fAllocator = nullptr;
	AutoPtr<dng_memory_block> fSrcBuffer[kMaxMPThreads];
	AutoPtr<dng_memory_block> fDstBuffer[kMaxMPThreads];
	std::vector<double> fCoords[kMaxMPThreads];
};

bool IsLensProfileOpcode(const dng_opcode &op) {
	switch (op.OpcodeID()) {
	case dngOpcode_WarpRectilinear:
	case dngOpcode_WarpRectilinear2:
	case dngOpcode_WarpFisheye:
	case dngOpcode_FixVignetteRadial:
	case dngOpcode_GainMap:
		return true;
	default:
		return false;
	}
}

// Multithreaded bit-exact 2x2 RGB Bayer bilinear demosaic matching
// dng_mosaic_info::InterpolateGeneric / RefBilinearRow16 bit-for-bit.
class FilmBayerInterpolateTask final : public dng_area_task {
public:
	FilmBayerInterpolateTask(const dng_image &srcImage, dng_image &dstImage, uint32 srcPlane,
							 uint32 gPlane, uint32 c00, uint32 c11, bool gDiag0)
		: dng_area_task("FilmBayerInterpolateTask"),
		  fSrcImage(srcImage),
		  fDstImage(dstImage),
		  fSrcPlane(srcPlane),
		  fGPlane(gPlane),
		  fC00(c00),
		  fC11(c11),
		  fGDiag0(gDiag0) {
		fMinTaskArea = 64 * 256;
		fMaxTileSize = dng_point(64, 512);
	}

	void Start(uint32 threadCount, const dng_rect & /* dstArea */, const dng_point &tileSize,
			   dng_memory_allocator *allocator, dng_abort_sniffer * /* sniffer */) override {
		const dng_point srcSize(SafeInt32Add(tileSize.v, 4), SafeInt32Add(tileSize.h, 4));
		const uint32 srcBytes = ComputeBufferSize(ttShort, srcSize, 1, padNone);
		const uint32 dstBytes = ComputeBufferSize(ttShort, tileSize, 3, padNone);
		for (uint32 i = 0; i < threadCount; i++) {
			fSrcBuf[i].Reset(allocator->Allocate(srcBytes));
			fDstBuf[i].Reset(allocator->Allocate(dstBytes));
		}
	}

	void Process(uint32 threadIndex, const dng_rect &dstTile, dng_abort_sniffer *sniffer) override {
		const dng_rect srcTile(
			SafeInt32Sub(dstTile.t, 2),
			SafeInt32Sub(dstTile.l, 2),
			SafeInt32Add(dstTile.b, 2),
			SafeInt32Add(dstTile.r, 2));
		dng_pixel_buffer srcBuffer(srcTile, fSrcPlane, 1, ttShort, pcInterleaved, fSrcBuf[threadIndex]->Buffer());
		fSrcImage.Get(srcBuffer, dng_image::edge_repeat, 2, 2);

		// Output pcInterleaved so dng_simple_image::Put reduces to row-wise memcpy.
		dng_pixel_buffer dstBuffer(dstTile, 0, 3, ttShort, pcInterleaved, fDstBuf[threadIndex]->Buffer());
		const int32 srcRowStep = srcBuffer.fRowStep;
		const uint32 cols = dstTile.W();
		const uint32 pG = fGPlane;

#if defined(__aarch64__) || defined(__ARM_NEON)
		auto avg4 = [](uint16x8_t a, uint16x8_t b, uint16x8_t c, uint16x8_t d) -> uint16x8_t {
			const uint32x4_t lo = vaddq_u32(vaddl_u16(vget_low_u16(a), vget_low_u16(b)),
											vaddl_u16(vget_low_u16(c), vget_low_u16(d)));
			const uint32x4_t hi = vaddq_u32(vaddl_u16(vget_high_u16(a), vget_high_u16(b)),
											vaddl_u16(vget_high_u16(c), vget_high_u16(d)));
			return vcombine_u16(vrshrn_n_u32(lo, 2), vrshrn_n_u32(hi, 2));
		};
#endif

		for (int32 row = dstTile.t; row < dstTile.b; row++) {
			dng_abort_sniffer::SniffForAbort(sniffer);
			const uint16 *cur = srcBuffer.ConstPixel_uint16(row, dstTile.l, fSrcPlane);
			const uint16 *prev = cur - srcRowStep;
			const uint16 *next = cur + srcRowStep;
			uint16 *dst = dstBuffer.DirtyPixel_uint16(row, dstTile.l, 0);

			const uint32 ry = (uint32) row & 1u;
			const uint32 pSame = (ry == 0u) ? fC00 : fC11;
			const uint32 pOther = (ry == 0u) ? fC11 : fC00;
			const bool greenFirst = (((uint32) (row & 1) == (uint32) (dstTile.l & 1)) == fGDiag0);

			uint32 x = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
			if (!greenFirst) {
				for (; x + 16 <= cols; x += 16) {
					const uint16x8x2_t prevL = vld2q_u16(prev + x - 1);
					const uint16x8x2_t prevR = vld2q_u16(prev + x + 1);
					const uint16x8x2_t curL  = vld2q_u16(cur + x - 1);
					const uint16x8x2_t curR  = vld2q_u16(cur + x + 1);
					const uint16x8x2_t nextL = vld2q_u16(next + x - 1);
					const uint16x8x2_t nextR = vld2q_u16(next + x + 1);

					const uint16x8_t sameE  = curL.val[1];
					const uint16x8_t gE     = avg4(prevL.val[1], nextL.val[1], curL.val[0], curR.val[0]);
					const uint16x8_t otherE = avg4(prevL.val[0], prevR.val[0], nextL.val[0], nextR.val[0]);

					const uint16x8_t sameO  = vrhaddq_u16(curL.val[1], curR.val[1]);
					const uint16x8_t gO     = curR.val[0];
					const uint16x8_t otherO = vrhaddq_u16(prevR.val[0], nextR.val[0]);

					uint16x8x3_t lo, hi;
					lo.val[pSame]  = vzip1q_u16(sameE, sameO);
					hi.val[pSame]  = vzip2q_u16(sameE, sameO);
					lo.val[pG]     = vzip1q_u16(gE, gO);
					hi.val[pG]     = vzip2q_u16(gE, gO);
					lo.val[pOther] = vzip1q_u16(otherE, otherO);
					hi.val[pOther] = vzip2q_u16(otherE, otherO);
					vst3q_u16(dst + (size_t) x * 3, lo);
					vst3q_u16(dst + (size_t) (x + 8) * 3, hi);
				}
			} else {
				for (; x + 16 <= cols; x += 16) {
					const uint16x8x2_t prevL = vld2q_u16(prev + x - 1);
					const uint16x8x2_t prevR = vld2q_u16(prev + x + 1);
					const uint16x8x2_t curL  = vld2q_u16(cur + x - 1);
					const uint16x8x2_t curR  = vld2q_u16(cur + x + 1);
					const uint16x8x2_t nextL = vld2q_u16(next + x - 1);
					const uint16x8x2_t nextR = vld2q_u16(next + x + 1);

					const uint16x8_t sameE  = vrhaddq_u16(curL.val[0], curR.val[0]);
					const uint16x8_t gE     = curL.val[1];
					const uint16x8_t otherE = vrhaddq_u16(prevL.val[1], nextL.val[1]);

					const uint16x8_t sameO  = curR.val[0];
					const uint16x8_t gO     = avg4(prevR.val[0], nextR.val[0], curL.val[1], curR.val[1]);
					const uint16x8_t otherO = avg4(prevL.val[1], prevR.val[1], nextL.val[1], nextR.val[1]);

					uint16x8x3_t lo, hi;
					lo.val[pSame]  = vzip1q_u16(sameE, sameO);
					hi.val[pSame]  = vzip2q_u16(sameE, sameO);
					lo.val[pG]     = vzip1q_u16(gE, gO);
					hi.val[pG]     = vzip2q_u16(gE, gO);
					lo.val[pOther] = vzip1q_u16(otherE, otherO);
					hi.val[pOther] = vzip2q_u16(otherE, otherO);
					vst3q_u16(dst + (size_t) x * 3, lo);
					vst3q_u16(dst + (size_t) (x + 8) * 3, hi);
				}
			}
#endif
			if (!greenFirst) {
				for (; x + 1 < cols; x += 2) {
					uint16 *d0 = dst + (size_t) x * 3;
					d0[pSame]  = cur[x];
					d0[pG]     = (uint16) (((uint32) prev[x] + next[x] + cur[(int32) x - 1] + cur[x + 1] + 2u) >> 2);
					d0[pOther] = (uint16) (((uint32) prev[(int32) x - 1] + prev[x + 1] + next[(int32) x - 1] + next[x + 1] + 2u) >> 2);
					uint16 *d1 = d0 + 3;
					const uint32 x1 = x + 1;
					d1[pSame]  = (uint16) (((uint32) cur[x] + cur[x1 + 1] + 1u) >> 1);
					d1[pG]     = cur[x1];
					d1[pOther] = (uint16) (((uint32) prev[x1] + next[x1] + 1u) >> 1);
				}
				if (x < cols) {
					uint16 *d0 = dst + (size_t) x * 3;
					d0[pSame]  = cur[x];
					d0[pG]     = (uint16) (((uint32) prev[x] + next[x] + cur[(int32) x - 1] + cur[x + 1] + 2u) >> 2);
					d0[pOther] = (uint16) (((uint32) prev[(int32) x - 1] + prev[x + 1] + next[(int32) x - 1] + next[x + 1] + 2u) >> 2);
				}
			} else {
				for (; x + 1 < cols; x += 2) {
					uint16 *d0 = dst + (size_t) x * 3;
					d0[pSame]  = (uint16) (((uint32) cur[(int32) x - 1] + cur[x + 1] + 1u) >> 1);
					d0[pG]     = cur[x];
					d0[pOther] = (uint16) (((uint32) prev[x] + next[x] + 1u) >> 1);
					uint16 *d1 = d0 + 3;
					const uint32 x1 = x + 1;
					d1[pSame]  = cur[x1];
					d1[pG]     = (uint16) (((uint32) prev[x1] + next[x1] + cur[x] + cur[x1 + 1] + 2u) >> 2);
					d1[pOther] = (uint16) (((uint32) prev[x] + prev[x1 + 1] + next[x] + next[x1 + 1] + 2u) >> 2);
				}
				if (x < cols) {
					uint16 *d0 = dst + (size_t) x * 3;
					d0[pSame]  = (uint16) (((uint32) cur[(int32) x - 1] + cur[x + 1] + 1u) >> 1);
					d0[pG]     = cur[x];
					d0[pOther] = (uint16) (((uint32) prev[x] + next[x] + 1u) >> 1);
				}
			}
		}

		fDstImage.Put(dstBuffer);
	}

private:
	const dng_image &fSrcImage;
	dng_image &fDstImage;
	uint32 fSrcPlane;
	uint32 fGPlane;
	uint32 fC00;
	uint32 fC11;
	bool fGDiag0;
	AutoPtr<dng_memory_block> fSrcBuf[kMaxMPThreads];
	AutoPtr<dng_memory_block> fDstBuf[kMaxMPThreads];
};

class FilmMosaicInfo final : public dng_mosaic_info {
public:
	void InterpolateGeneric(dng_host &host, dng_negative &negative, const dng_image &srcImage,
							dng_image &dstImage, uint32 srcPlane) const override {
		if (fCFAPatternSize == dng_point(2, 2) &&
			fCFALayout == 1 &&
			fColorPlanes == 3 &&
			FullScale() == dng_point(1, 1) &&
			srcImage.PixelType() == ttShort &&
			dstImage.PixelType() == ttShort &&
			dstImage.Planes() == 3 &&
			dstImage.Bounds().t >= 0 &&
			dstImage.Bounds().l >= 0 &&
			dstImage.Bounds().NotEmpty()) {
			uint32 planeOf[2][2] = {};
			uint32 counts[3] = {0, 0, 0};
			bool valid = true;
			for (uint32 r = 0; r < 2 && valid; r++) {
				for (uint32 c = 0; c < 2 && valid; c++) {
					const uint8 key = fCFAPattern[r][c];
					uint32 matched = 3;
					for (uint32 p = 0; p < 3; p++) {
						if (key == fCFAPlaneColor[p]) {
							matched = p;
							break;
						}
					}
					if (matched >= 3) {
						valid = false;
					} else {
						planeOf[r][c] = matched;
						counts[matched]++;
					}
				}
			}
			uint32 gPlane = 3;
			if (valid) {
				for (uint32 p = 0; p < 3; p++) {
					if (counts[p] == 2) gPlane = p;
					else if (counts[p] != 1) valid = false;
				}
			}
			if (valid && gPlane < 3) {
				const bool diag0 = (planeOf[0][0] == gPlane && planeOf[1][1] == gPlane);
				const bool diag1 = (planeOf[0][1] == gPlane && planeOf[1][0] == gPlane);
				if (diag0 != diag1) {
					const uint32 c00 = diag0 ? planeOf[0][1] : planeOf[0][0];
					const uint32 c11 = diag0 ? planeOf[1][0] : planeOf[1][1];
					FilmBayerInterpolateTask task(srcImage, dstImage, srcPlane, gPlane, c00, c11, diag0);
					host.PerformAreaTask(task, dstImage.Bounds(), nullptr);
					return;
				}
			}
		}
		dng_mosaic_info::InterpolateGeneric(host, negative, srcImage, dstImage, srcPlane);
	}
};

// Fast bit-exact WarpRectilinear / WarpRectilinear2 task matching
// dng_filter_warp bit-for-bit without per-pixel virtual dispatch or
// redundant 3x coordinate/weight computation when all planes share params.
class FilmWarpRectilinearTask final : public dng_filter_task {
public:
	FilmWarpRectilinearTask(const dng_image &srcImage, dng_image &dstImage,
							const dng_negative &negative,
							const dng_warp_params_rectilinear &params)
		: dng_filter_task("FilmWarpRectilinearTask", srcImage, dstImage),
		  fParams(params),
		  fPixelScaleV(1.0 / negative.PixelAspectRatio()),
		  fPixelScaleVInv(1.0 / fPixelScaleV) {
		fSrcPixelType = ttFloat;
		fDstPixelType = ttFloat;
		fIsRadNOP = fParams.IsRadNOPAll();
		fIsTanNOP = fParams.IsTanNOPAll();
		if (dstImage.Planes() > kMaxColorPlanes || !fParams.IsValidForNegative(negative)) {
			ThrowBadFormat();
		}
		if (fIsRadNOP && fIsTanNOP) {
			ThrowProgramError();
		}
		const dng_rect bounds = srcImage.Bounds();
		fCenter.h = Lerp_real64((real64) bounds.l, (real64) bounds.r, fParams.fCenter.h);
		fCenter.v = Lerp_real64((real64) bounds.t, (real64) bounds.b, fParams.fCenter.v);
		{
			dng_rect squareBounds(bounds);
			squareBounds.b = squareBounds.t + Round_int32(fPixelScaleV * (real64) squareBounds.H());
			const dng_point_real64 squareCenter(
				Lerp_real64((real64) squareBounds.t, (real64) squareBounds.b, fParams.fCenter.v),
				Lerp_real64((real64) squareBounds.l, (real64) squareBounds.r, fParams.fCenter.h));
			fNormRadius = MaxDistancePointToRect(squareCenter, squareBounds);
			fInvNormRadius = 1.0 / fNormRadius;
		}
		fParams.PropagateToAllPlanes(fDstPlanes);

		fUseReciprocal = fParams.fRadParams.fUseReciprocal;
		for (uint32 p = 0; p < fDstPlanes; p++) {
			const real64 lo = fParams.fRadParams.fValidRange[p][0];
			const real64 hi = fParams.fRadParams.fValidRange[p][1];
			fMinR2[p] = lo * lo;
			fMaxR2[p] = hi * hi;
			int32 top = 0;
			for (int32 i = (int32) dng_warp_params_radial::kMaxTerms - 1; i > 0; i--) {
				if (fParams.fRadParams.fData[p][i] != 0.0) {
					top = i;
					break;
				}
			}
			fTopTerm[p] = top;
			fTan0[p] = fParams.fTanParams[p][0];
			fTan1[p] = fParams.fTanParams[p][1];
		}

		bool same = (fDstPlanes == 3);
		for (uint32 p = 1; p < fDstPlanes && same; p++) {
			if (fTopTerm[p] != fTopTerm[0] || fMinR2[p] != fMinR2[0] || fMaxR2[p] != fMaxR2[0] ||
				fTan0[p] != fTan0[0] || fTan1[p] != fTan1[0]) {
				same = false;
				break;
			}
			for (int32 i = 0; i <= fTopTerm[0]; i++) {
				if (fParams.fRadParams.fData[p][i] != fParams.fRadParams.fData[0][i]) {
					same = false;
					break;
				}
			}
		}
		fSamePlanes = same;
	}

	void Initialize(dng_host &host) {
		fWeights.Initialize(dng_resample_bicubic::Get(), host.Allocator());
	}

	uint32 WeightsWidth() const { return fWeights.Width(); }

	dng_rect SrcArea(const dng_rect &dstArea) override {
		int32 xMin = INT32_MAX;
		int32 xMax = INT32_MIN;
		int32 yMin = INT32_MAX;
		int32 yMax = INT32_MIN;
		const uint32 loopPlanes = fSamePlanes ? 1u : fDstPlanes;
		for (uint32 plane = 0; plane < loopPlanes; plane++) {
			for (int32 c = dstArea.l; c < dstArea.r; c++) {
				{
					const dng_point_real64 src = EvalSrcPos((real64) dstArea.t, (real64) c, plane);
					yMin = Min_int32(yMin, ConvertDoubleToInt32(std::floor(src.v)));
				}
				{
					const dng_point_real64 src = EvalSrcPos((real64) (dstArea.b - 1), (real64) c, plane);
					yMax = Max_int32(yMax, ConvertDoubleToInt32(std::ceil(src.v)));
				}
			}
			for (int32 r = dstArea.t; r < dstArea.b; r++) {
				{
					const dng_point_real64 src = EvalSrcPos((real64) r, (real64) dstArea.l, plane);
					xMin = Min_int32(xMin, ConvertDoubleToInt32(std::floor(src.h)));
				}
				{
					const dng_point_real64 src = EvalSrcPos((real64) r, (real64) (dstArea.r - 1), plane);
					xMax = Max_int32(xMax, ConvertDoubleToInt32(std::ceil(src.h)));
				}
			}
		}
		const int32 pad = ConvertUint32ToInt32(fWeights.Radius());
		xMin = SafeInt32Sub(xMin, pad);
		yMin = SafeInt32Sub(yMin, pad);
		xMax = SafeInt32Add(SafeInt32Add(xMax, pad), 1);
		yMax = SafeInt32Add(SafeInt32Add(yMax, pad), 1);
		return dng_rect(yMin, xMin, yMax, xMax) & fSrcImage.Bounds();
	}

	dng_point SrcTileSize(const dng_point &dstTileSize) override {
		DNG_REQUIRE(dstTileSize.v > 0 && dstTileSize.h > 0, "Invalid tile size.");
		const real64 maxDstGap = fInvNormRadius * std::hypot((real64) dstTileSize.h, (real64) dstTileSize.v);
		dng_point srcTileSize;
		if (maxDstGap >= 1.0) {
			srcTileSize = SrcArea(fDstImage.Bounds()).Size();
		} else {
			const real64 maxSrcGap = fParams.MaxSrcRadiusGap(maxDstGap);
			const int32 dim = ConvertDoubleToInt32(std::ceil(maxSrcGap * fNormRadius));
			srcTileSize = dng_point(dim, dim);
		}
		srcTileSize.h = SafeInt32Add(srcTileSize.h, ConvertUint32ToInt32(fWeights.Width()));
		srcTileSize.v = SafeInt32Add(srcTileSize.v, ConvertUint32ToInt32(fWeights.Width()));

		const dng_rect_real64 bounds(fSrcImage.Bounds());
		const dng_point_real64 minDst((bounds.t - fCenter.v) * fInvNormRadius,
									  (bounds.l - fCenter.h) * fInvNormRadius);
		const dng_point_real64 maxDst((bounds.b - 1.0 - fCenter.v) * fInvNormRadius,
									  (bounds.r - 1.0 - fCenter.h) * fInvNormRadius);
		const dng_point_real64 srcTanGap = fParams.MaxSrcTanGap(minDst, maxDst);
		srcTileSize.v = SafeInt32Add(srcTileSize.v, ConvertDoubleToInt32(std::ceil(srcTanGap.v * fNormRadius)));
		srcTileSize.h = SafeInt32Add(srcTileSize.h, ConvertDoubleToInt32(std::ceil(srcTanGap.h * fNormRadius)));
		DNG_REQUIRE(srcTileSize.v > 0 && srcTileSize.h > 0, "Invalid source tile size in FilmWarpRectilinearTask");
		return srcTileSize;
	}

	void ProcessArea(uint32 /* threadIndex */, dng_pixel_buffer &srcBuffer, dng_pixel_buffer &dstBuffer) override {
		const int32 wCount = (int32) fWeights.Width();
		const int32 offset = fWeights.Offset();
		const real64 numSubsamples = (real64) kResampleSubsampleCount2D;
		const dng_rect srcArea = srcBuffer.fArea;
		const dng_rect dstArea = dstBuffer.fArea;
		const int32 srcRowStep = (int32) srcBuffer.RowStep();
		const int32 srcPlaneStep = (int32) srcBuffer.fPlaneStep;
		const int32 dstRowStep = (int32) dstBuffer.RowStep();
		const int32 hMin = srcArea.l;
		const int32 hMax = SafeInt32Sub(SafeInt32Sub(srcArea.r, wCount), 1);
		const int32 vMin = srcArea.t;
		const int32 vMax = SafeInt32Sub(SafeInt32Sub(srcArea.b, wCount), 1);
		if (hMax < hMin || vMax < vMin) {
			ThrowBadFormat("Empty source area in FilmWarpRectilinearTask.");
		}
		const dng_rect_real64 srcImg(fSrcImage.Bounds());
		const real64 srcMinH = srcImg.l, srcMaxH = srcImg.r - 1.0;
		const real64 srcMinV = srcImg.t, srcMaxV = srcImg.b - 1.0;

#if defined(__aarch64__)
		// Share coordinates for a common RGB warp. With lateral chromatic
		// aberration the same kernel runs once for each plane's polynomial.
		const auto renderVectors = [&](uint32 plane, real64 dv, real64 nv, real64 sv, real64 vv,
									   auto *...channels) -> uint32 {
			if (wCount != 4 || srcBuffer.fColStep != 1 || dstBuffer.fColStep != 1) return 0;
			const film_neon::Warp warp{fParams.fRadParams.fData[plane], fTopTerm[plane],
				fMinR2[plane], fMaxR2[plane], fTan0[plane], fTan1[plane], fIsTanNOP,
				fIsRadNOP, fUseReciprocal, fCenter.h, fCenter.v, fInvNormRadius,
				fNormRadius, fPixelScaleVInv, srcMinH, srcMaxH, srcMinV, srcMaxV,
				hMin, hMax, vMin, vMax, offset};
			int32 x = dstArea.l;
			for (; dstArea.r - x >= 4; x += 4) {
				film_neon::Warp::Sample samples[4];
				if (!warp.coordinates(x, dv, nv, sv, vv, samples) ||
					!warp.coordinates(x + 2, dv, nv, sv, vv, samples + 2)) break;
				const real32 *src[4], *weights[4];
				for (int k = 0; k < 4; ++k) {
					const auto &p = samples[k];
					weights[k] = fWeights.Weights32(dng_point(p.fy, p.fx));
					src[k] = srcBuffer.ConstPixel_real32(p.y, p.x, plane);
				}
				real32 *out[] = {(channels + (x - dstArea.l))...};
				film_neon::bicubic<sizeof...(channels)>(src, weights, srcRowStep, srcPlaneStep, out);
			}
			return (uint32) (x - dstArea.l);
		};
#endif

		if (fSamePlanes && wCount == 4) {
			const real64 *radData = fParams.fRadParams.fData[0];
			const int32 top = fTopTerm[0];
			const real64 minR2 = fMinR2[0], maxR2 = fMaxR2[0];
			const real64 kt0 = fTan0[0], kt1 = fTan1[0];
			const bool isTanNOP = fIsTanNOP, isRadNOP = fIsRadNOP, useRecip = fUseReciprocal;

			real32 *dPtrR = dstBuffer.DirtyPixel_real32(dstArea.t, dstArea.l, 0);
			real32 *dPtrG = dstBuffer.DirtyPixel_real32(dstArea.t, dstArea.l, 1);
			real32 *dPtrB = dstBuffer.DirtyPixel_real32(dstArea.t, dstArea.l, 2);

			for (int32 dstRow = dstArea.t; dstRow < dstArea.b; dstRow++) {
				const real64 diffV = (real64) dstRow - fCenter.v;
				const real64 diffNormV = diffV * fInvNormRadius;
				const real64 diffNormScaledV = diffNormV * fPixelScaleV;
				const real64 diffNormSqrV = diffNormScaledV * diffNormScaledV;
				uint32 dstIdx = 0;

#if defined(__aarch64__)
				dstIdx = renderVectors(0, diffV, diffNormV, diffNormScaledV, diffNormSqrV, dPtrR, dPtrG, dPtrB);
#endif
				int32 dstCol = dstArea.l + (int32) dstIdx;
				for (; dstCol < dstArea.r; dstCol++, dstIdx++) {
					const real64 diffH = (real64) dstCol - fCenter.h;
					const real64 diffNormH = diffH * fInvNormRadius;
					const real64 diffNormSqrH = diffNormH * diffNormH;
					const real64 rr = Min_real64(diffNormSqrV + diffNormSqrH, 1.0);

					real64 sPosH, sPosV;
					if (isTanNOP) {
						const real64 ratio = EvalRatioInline(radData, top, minR2, maxR2, useRecip, rr);
						sPosH = fCenter.h + diffH * ratio;
						sPosV = fCenter.v + diffV * ratio;
					} else if (isRadNOP) {
						const real64 tanV = kt0 * (rr + 2.0 * diffNormSqrV) + (2.0 * kt1 * diffNormH * diffNormScaledV);
						const real64 tanH = kt1 * (rr + 2.0 * diffNormSqrH) + (2.0 * kt0 * diffNormH * diffNormScaledV);
						sPosH = fCenter.h + (diffH + (fNormRadius * tanH));
						sPosV = fCenter.v + (diffV + (fNormRadius * tanV * fPixelScaleVInv));
					} else {
						const real64 ratio = EvalRatioInline(radData, top, minR2, maxR2, useRecip, rr);
						const real64 tanV = kt0 * (rr + 2.0 * diffNormSqrV) + (2.0 * kt1 * diffNormH * diffNormScaledV);
						const real64 tanH = kt1 * (rr + 2.0 * diffNormSqrH) + (2.0 * kt0 * diffNormH * diffNormScaledV);
						sPosH = fCenter.h + fNormRadius * (diffNormH * ratio + tanH);
						sPosV = fCenter.v + fNormRadius * (diffNormV * ratio + tanV * fPixelScaleVInv);
					}

					sPosH = Min_real64(Max_real64(sPosH, srcMinH), srcMaxH);
					sPosV = Min_real64(Max_real64(sPosV, srcMinV), srcMaxV);

					int32 sIntV = ConvertDoubleToInt32(std::floor(sPosV));
					int32 sIntH = ConvertDoubleToInt32(std::floor(sPosH));
					int32 sFctV = ConvertDoubleToInt32((sPosV - (real64) sIntV) * numSubsamples);
					int32 sFctH = ConvertDoubleToInt32((sPosH - (real64) sIntH) * numSubsamples);
					sIntV += offset;
					sIntH += offset;
					if (sIntH < hMin) { sIntH = hMin; sFctH = 0; }
					else if (sIntH > hMax) { sIntH = hMax; sFctH = 0; }
					if (sIntV < vMin) { sIntV = vMin; sFctV = 0; }
					else if (sIntV > vMax) { sIntV = vMax; sFctV = 0; }

					const real32 *w = fWeights.Weights32(dng_point(sFctV, sFctH));
					const real32 *sR = srcBuffer.ConstPixel_real32(sIntV, sIntH, 0);
					const real32 *sG = sR + srcPlaneStep;
					const real32 *sB = sG + srcPlaneStep;

					real32 tR = 0.0f, tG = 0.0f, tB = 0.0f;
					for (int32 i = 0; i < 4; i++) {
						const real32 w0 = w[0], w1 = w[1], w2 = w[2], w3 = w[3];
						tR += w0 * sR[0]; tR += w1 * sR[1]; tR += w2 * sR[2]; tR += w3 * sR[3];
						tG += w0 * sG[0]; tG += w1 * sG[1]; tG += w2 * sG[2]; tG += w3 * sG[3];
						tB += w0 * sB[0]; tB += w1 * sB[1]; tB += w2 * sB[2]; tB += w3 * sB[3];
						w += 4;
						sR += srcRowStep;
						sG += srcRowStep;
						sB += srcRowStep;
					}
					dPtrR[dstIdx] = Pin_real32(tR);
					dPtrG[dstIdx] = Pin_real32(tG);
					dPtrB[dstIdx] = Pin_real32(tB);
				}
				dPtrR += dstRowStep;
				dPtrG += dstRowStep;
				dPtrB += dstRowStep;
			}
			return;
		}

		// Per-plane path (e.g. lateral CA with distinct R/G/B polynomial params).
		for (uint32 plane = 0; plane < dstBuffer.fPlanes; plane++) {
			const real64 *radData = fParams.fRadParams.fData[plane];
			const int32 top = fTopTerm[plane];
			const real64 minR2 = fMinR2[plane], maxR2 = fMaxR2[plane];
			const real64 kt0 = fTan0[plane], kt1 = fTan1[plane];
			const bool isTanNOP = fIsTanNOP, isRadNOP = fIsRadNOP, useRecip = fUseReciprocal;
			real32 *dPtr = dstBuffer.DirtyPixel_real32(dstArea.t, dstArea.l, plane);

			for (int32 dstRow = dstArea.t; dstRow < dstArea.b; dstRow++) {
				const real64 diffV = (real64) dstRow - fCenter.v;
				const real64 diffNormV = diffV * fInvNormRadius;
				const real64 diffNormScaledV = diffNormV * fPixelScaleV;
				const real64 diffNormSqrV = diffNormScaledV * diffNormScaledV;
				uint32 dstIdx = 0;

#if defined(__aarch64__)
				dstIdx = renderVectors(plane, diffV, diffNormV, diffNormScaledV, diffNormSqrV, dPtr);
#endif
				int32 dstCol = dstArea.l + (int32) dstIdx;
				for (; dstCol < dstArea.r; dstCol++, dstIdx++) {
					const real64 diffH = (real64) dstCol - fCenter.h;
					const real64 diffNormH = diffH * fInvNormRadius;
					const real64 diffNormSqrH = diffNormH * diffNormH;
					const real64 rr = Min_real64(diffNormSqrV + diffNormSqrH, 1.0);

					real64 sPosH, sPosV;
					if (isTanNOP) {
						const real64 ratio = EvalRatioInline(radData, top, minR2, maxR2, useRecip, rr);
						sPosH = fCenter.h + diffH * ratio;
						sPosV = fCenter.v + diffV * ratio;
					} else if (isRadNOP) {
						const real64 tanV = kt0 * (rr + 2.0 * diffNormSqrV) + (2.0 * kt1 * diffNormH * diffNormScaledV);
						const real64 tanH = kt1 * (rr + 2.0 * diffNormSqrH) + (2.0 * kt0 * diffNormH * diffNormScaledV);
						sPosH = fCenter.h + (diffH + (fNormRadius * tanH));
						sPosV = fCenter.v + (diffV + (fNormRadius * tanV * fPixelScaleVInv));
					} else {
						const real64 ratio = EvalRatioInline(radData, top, minR2, maxR2, useRecip, rr);
						const real64 tanV = kt0 * (rr + 2.0 * diffNormSqrV) + (2.0 * kt1 * diffNormH * diffNormScaledV);
						const real64 tanH = kt1 * (rr + 2.0 * diffNormSqrH) + (2.0 * kt0 * diffNormH * diffNormScaledV);
						sPosH = fCenter.h + fNormRadius * (diffNormH * ratio + tanH);
						sPosV = fCenter.v + fNormRadius * (diffNormV * ratio + tanV * fPixelScaleVInv);
					}

					sPosH = Min_real64(Max_real64(sPosH, srcMinH), srcMaxH);
					sPosV = Min_real64(Max_real64(sPosV, srcMinV), srcMaxV);

					int32 sIntV = ConvertDoubleToInt32(std::floor(sPosV));
					int32 sIntH = ConvertDoubleToInt32(std::floor(sPosH));
					int32 sFctV = ConvertDoubleToInt32((sPosV - (real64) sIntV) * numSubsamples);
					int32 sFctH = ConvertDoubleToInt32((sPosH - (real64) sIntH) * numSubsamples);
					sIntV += offset;
					sIntH += offset;
					if (sIntH < hMin) { sIntH = hMin; sFctH = 0; }
					else if (sIntH > hMax) { sIntH = hMax; sFctH = 0; }
					if (sIntV < vMin) { sIntV = vMin; sFctV = 0; }
					else if (sIntV > vMax) { sIntV = vMax; sFctV = 0; }

					const real32 *w = fWeights.Weights32(dng_point(sFctV, sFctH));
					const real32 *s = srcBuffer.ConstPixel_real32(sIntV, sIntH, plane);
					real32 total = 0.0f;
					if (wCount == 4) {
						for (int32 i = 0; i < 4; i++) {
							total += w[0] * s[0]; total += w[1] * s[1];
							total += w[2] * s[2]; total += w[3] * s[3];
							w += 4;
							s += srcRowStep;
						}
					} else {
						for (int32 i = 0; i < wCount; i++) {
							for (int32 j = 0; j < wCount; j++) {
								total += w[j] * s[j];
							}
							w += wCount;
							s += srcRowStep;
						}
					}
					dPtr[dstIdx] = Pin_real32(total);
				}
				dPtr += dstRowStep;
			}
		}
	}

private:
	static inline real64 EvalRatioInline(const real64 *data, int32 top, real64 minR2,
										 real64 maxR2, bool useRecip, real64 r2) {
		r2 = Pin_real64(minR2, r2, maxR2);
		const real64 r = std::sqrt(r2);
		real64 poly = data[top];
		for (int32 i = top - 1; i >= 0; i--) {
			poly = (poly * r) + data[i];
		}
		return useRecip ? (1.0 / poly) : poly;
	}

	dng_point_real64 EvalSrcPos(real64 dstRow, real64 dstCol, uint32 plane) const {
		const real64 diffV = dstRow - fCenter.v;
		const real64 diffH = dstCol - fCenter.h;
		const real64 diffNormV = diffV * fInvNormRadius;
		const real64 diffNormH = diffH * fInvNormRadius;
		const real64 diffNormScaledV = diffNormV * fPixelScaleV;
		const real64 diffNormSqrV = diffNormScaledV * diffNormScaledV;
		const real64 diffNormSqrH = diffNormH * diffNormH;
		const real64 rr = Min_real64(diffNormSqrV + diffNormSqrH, 1.0);
		if (fIsTanNOP) {
			const real64 ratio = EvalRatioInline(
				fParams.fRadParams.fData[plane], fTopTerm[plane],
				fMinR2[plane], fMaxR2[plane], fUseReciprocal, rr);
			return dng_point_real64(fCenter.v + diffV * ratio, fCenter.h + diffH * ratio);
		}
		const real64 kt0 = fTan0[plane], kt1 = fTan1[plane];
		const real64 tanV = kt0 * (rr + 2.0 * diffNormSqrV) + (2.0 * kt1 * diffNormH * diffNormScaledV);
		const real64 tanH = kt1 * (rr + 2.0 * diffNormSqrH) + (2.0 * kt0 * diffNormH * diffNormScaledV);
		if (fIsRadNOP) {
			return dng_point_real64(
				fCenter.v + (diffV + (fNormRadius * tanV * fPixelScaleVInv)),
				fCenter.h + (diffH + (fNormRadius * tanH)));
		}
		const real64 ratio = EvalRatioInline(
			fParams.fRadParams.fData[plane], fTopTerm[plane],
			fMinR2[plane], fMaxR2[plane], fUseReciprocal, rr);
		return dng_point_real64(
			fCenter.v + fNormRadius * (diffNormV * ratio + tanV * fPixelScaleVInv),
			fCenter.h + fNormRadius * (diffNormH * ratio + tanH));
	}

	dng_warp_params_rectilinear fParams;
	dng_point_real64 fCenter;
	dng_resample_weights_2d fWeights;
	real64 fNormRadius = 1.0;
	real64 fInvNormRadius = 1.0;
	bool fIsRadNOP = false;
	bool fIsTanNOP = false;
	bool fUseReciprocal = false;
	bool fSamePlanes = false;
	const real64 fPixelScaleV;
	const real64 fPixelScaleVInv;
	real64 fMinR2[kMaxColorPlanes] = {};
	real64 fMaxR2[kMaxColorPlanes] = {};
	real64 fTan0[kMaxColorPlanes] = {};
	real64 fTan1[kMaxColorPlanes] = {};
	int32 fTopTerm[kMaxColorPlanes] = {};
};

void ApplyFastWarpRectilinear(dng_opcode_BaseWarpRectilinear &op, dng_host &host,
							  dng_negative &negative, AutoPtr<dng_image> &image) {
	if (!image.Get() || image->Planes() < 1 || image->Planes() > kMaxColorPlanes) {
		op.dng_opcode_BaseWarpRectilinear::Apply(host, negative, image);
		return;
	}
	AutoPtr<dng_image> dstImage(host.Make_dng_image(image->Bounds(), image->Planes(), image->PixelType()));
	FilmWarpRectilinearTask filter(*image, *dstImage, negative, op.Params());
	filter.Initialize(host);
	host.PerformAreaTask(filter, image->Bounds());
	image.Reset(dstImage.Release());
}

class FilmOpcodeWarpRectilinear final : public dng_opcode_WarpRectilinear {
public:
	explicit FilmOpcodeWarpRectilinear(dng_stream &stream) : dng_opcode_WarpRectilinear(stream) {}
	void Apply(dng_host &host, dng_negative &negative, AutoPtr<dng_image> &image) override {
		ApplyFastWarpRectilinear(*this, host, negative, image);
	}
};

class FilmOpcodeWarpRectilinear2 final : public dng_opcode_WarpRectilinear2 {
public:
	explicit FilmOpcodeWarpRectilinear2(dng_stream &stream) : dng_opcode_WarpRectilinear2(stream) {}
	void Apply(dng_host &host, dng_negative &negative, AutoPtr<dng_image> &image) override {
		ApplyFastWarpRectilinear(*this, host, negative, image);
	}
};

#include "linearize.h"
#include "bayer_gains.h"

#include "linear_render.h"

class FilmNegative final : public dng_negative {
public:
	explicit FilmNegative(dng_host &host) : dng_negative(host) {}

	static dng_negative *Make(dng_host &host) {
		AutoPtr<FilmNegative> result(new FilmNegative(host));
		result->Initialize();
		return result.Release();
	}

	// dng_render_task::ProcessArea calls fNegative.GetProfileByID() on every tile
	// solely to check HasProfileGainTableMap() / ShareProfileGainTableMap(). On
	// phone DNGs carrying a multi-megabyte ProfileLookTable, deep-copying the
	// profile on 768+ tiles copies >1 GB of LUT data unnecessarily. Cache the
	// PGTM shared_ptr once per render between task.Start() and task.Finish().
	void PrepareFastRenderProfile(const dng_camera_profile_id &id) {
		fFastProfileActive = false;
		dng_camera_profile full;
		fFastProfileFound = GetProfileByID(id, full);
		fFastProfilePgtm = (fFastProfileFound && full.HasProfileGainTableMap())
			? full.ShareProfileGainTableMap()
			: nullptr;
		fFastProfileId = id;
		fFastProfileActive = true;
	}

	void ClearFastRenderProfile() {
		fFastProfileActive = false;
		fFastProfileFound = false;
		fFastProfilePgtm.reset();
	}

protected:
	dng_linearization_info *MakeLinearizationInfo() override {
		return new FilmLinearizationInfo();
	}

	dng_mosaic_info *MakeMosaicInfo() override {
		return new FilmMosaicInfo();
	}

	bool GetProfileByIDFromList(const dng_profile_metadata_list &list,
								const dng_camera_profile_id &id,
								dng_camera_profile &foundProfile,
								bool useDefaultIfNoMatch,
								const dng_camera_profile_group_selector *groupSelector) const override {
		if (fFastProfileActive && useDefaultIfNoMatch && groupSelector == nullptr && id == fFastProfileId) {
			if (!fFastProfileFound) return false;
			foundProfile = dng_camera_profile();
			if (fFastProfilePgtm) {
				foundProfile.SetProfileGainTableMap(fFastProfilePgtm);
			}
			return true;
		}
		return dng_negative::GetProfileByIDFromList(list, id, foundProfile, useDefaultIfNoMatch, groupSelector);
	}

private:
	bool fFastProfileActive = false;
	bool fFastProfileFound = false;
	dng_camera_profile_id fFastProfileId;
	std::shared_ptr<const dng_gain_table_map> fFastProfilePgtm;
};

class DirectPwriteImage;
thread_local DirectPwriteImage *gActiveDirectImage = nullptr;
thread_local uint32 gActiveDirectTid = 0;

// Direct pwrite64 output sink replacing MAP_SHARED mmap. Each worker buffers a
// compact contiguous strip of final oriented output rows (~1-2.5 MiB on 50MP,
// <=128 KiB under tight memory budgets) and flushes with one sequential pwrite64,
// eliminating page-fault storms, DTLB thrashing on FlipD portraits, and munmap shootdowns.
using DecodeClock = std::chrono::steady_clock;

static uint64_t DecodeMicros(DecodeClock::time_point start, DecodeClock::time_point end) {
	return (uint64_t) std::chrono::duration_cast<std::chrono::microseconds>(end - start).count();
}

class DirectPwriteImage final : public dng_image {
	std::atomic<uint64_t> fWriteUs{0};
public:
	struct StripGuard {
		DirectPwriteImage &img;
		uint32 tid;
		bool active = false;

		StripGuard(DirectPwriteImage &image, uint32 threadId, int32 start, int32 end)
			: img(image), tid(threadId) {
			img.BeginStrip(tid, start, end);
			active = true;
		}
		~StripGuard() {
			if (active) {
				img.AbortStrip();
			}
		}
		void Flush() {
			if (active) {
				active = false;
				img.FlushStrip(tid);
			}
		}
	};

	DirectPwriteImage(int fd, uint32 outW, uint32 outH, const dng_orientation &orientation,
					  uint32 slabLines, std::atomic<bool> *noSpaceOut)
		: dng_image(dng_rect((-orientation).FlipD() ? (int32) outW : (int32) outH,
							 (-orientation).FlipD() ? (int32) outH : (int32) outW),
					3, ttFloat),
		  fFd(fd),
		  fOutW(outW),
		  fOutH(outH),
		  fFlipD((-orientation).FlipD()),
		  fFlipH((-orientation).FlipH()),
		  fFlipV((-orientation).FlipV()),
		  fSlabLines(std::max<uint32>(1, slabLines)),
		  fNoSpace(noSpaceOut) {}

	dng_rect RepeatingTile() const override { return Bounds(); }

	bool FlipD() const { return fFlipD; }
	uint32 SlabLines() const { return fSlabLines; }

	void PrepareThreads(uint32 threads) {
		fSlots.resize(threads);
	}

	void BeginStrip(uint32 tid, int32 stripStart, int32 stripEnd) {
		StripSlot &slot = fSlots[tid];
		const uint32 lines = (uint32) (stripEnd - stripStart);
		const size_t floats = (size_t) lines * fOutW * 3;
		if (slot.slab.size() < floats) {
			slot.slab.resize(floats);
		}
		slot.stripStart = stripStart;
		slot.stripEnd = stripEnd;
		slot.lines = lines;
		slot.outRowBase = fFlipV ? (fOutH - (uint32) stripEnd) : (uint32) stripStart;
		gActiveDirectImage = this;
		gActiveDirectTid = tid;
	}

	uint64_t SlabWriteUs() const { return fWriteUs.load(std::memory_order_relaxed); }

	void FlushStrip(uint32 tid) {
		gActiveDirectImage = nullptr;
		const StripSlot &slot = fSlots[tid];
		if (slot.lines == 0) return;
		const size_t bytes = (size_t) slot.lines * fOutW * 12;
		const uint64_t offset = (uint64_t) slot.outRowBase * fOutW * 12;
		const auto start = DecodeClock::now();
		WriteAll(fFd, reinterpret_cast<const uint8_t *>(slot.slab.data()), bytes, offset, fNoSpace);
		// Sum across workers. This overlaps rendering, and can exceed wall time.
		fWriteUs.fetch_add(DecodeMicros(start, DecodeClock::now()), std::memory_order_relaxed);
	}

	void AbortStrip() {
		gActiveDirectImage = nullptr;
	}

protected:
	void DoGet(dng_pixel_buffer & /* buffer */) const override {
		ThrowProgramError("DirectPwriteImage is write-only");
	}

	void DoPut(const dng_pixel_buffer &buffer) override {
		const dng_rect area = buffer.fArea;
		if (area.IsEmpty()) return;
		if (buffer.fPixelType != ttFloat || buffer.fPlane != 0 || buffer.fPlanes != 3) {
			ThrowProgramError("DirectPwriteImage expects 3-plane float32 pixels");
		}
		if (gActiveDirectImage == this) {
			StripSlot &slot = fSlots[gActiveDirectTid];
			if (!fFlipD && area.t >= slot.stripStart && area.b <= slot.stripEnd) {
				PutRowStrip(buffer, slot);
				return;
			}
			if (fFlipD && area.l >= slot.stripStart && area.r <= slot.stripEnd) {
				PutColStrip(buffer, slot);
				return;
			}
		}
		PutFallbackUnbuffered(buffer);
	}

private:
	struct StripSlot {
		std::vector<real32> slab;
		int32 stripStart = 0;
		int32 stripEnd = 0;
		uint32 lines = 0;
		uint32 outRowBase = 0;
	};

	static void InterleaveForward(const real32 *sr, const real32 *sg, const real32 *sb,
								  real32 *dst, uint32 cols) {
		uint32 i = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
		for (; i + 4 <= cols; i += 4) {
			float32x4x3_t rgb;
			rgb.val[0] = vld1q_f32(sr + i);
			rgb.val[1] = vld1q_f32(sg + i);
			rgb.val[2] = vld1q_f32(sb + i);
			vst3q_f32(dst + (size_t) i * 3, rgb);
		}
#endif
		for (; i < cols; i++) {
			dst[(size_t) i * 3 + 0] = sr[i];
			dst[(size_t) i * 3 + 1] = sg[i];
			dst[(size_t) i * 3 + 2] = sb[i];
		}
	}

	void PutRowStrip(const dng_pixel_buffer &buffer, StripSlot &slot) {
		const dng_rect area = buffer.fArea;
		const uint32 cols = area.W();
		const int32 srcColStep = buffer.fColStep;
		const int32 srcPlaneStep = buffer.fPlaneStep;

		for (int32 r = area.t; r < area.b; r++) {
			const uint32 lr = fFlipV ? (uint32) (slot.stripEnd - 1 - r) : (uint32) (r - slot.stripStart);
			real32 *dstRow = slot.slab.data() + (size_t) lr * fOutW * 3;
			if (srcColStep == 1) {
				const real32 *sr = buffer.ConstPixel_real32(r, area.l, 0);
				const real32 *sg = sr + srcPlaneStep;
				const real32 *sb = sg + srcPlaneStep;
				if (!fFlipH) {
					InterleaveForward(sr, sg, sb, dstRow + (size_t) area.l * 3, cols);
				} else {
					const size_t baseCol = (size_t) (fOutW - 1 - (uint32) area.l);
					uint32 i = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
					auto reverse = [](const real32 *p) {
						const auto t = vrev64q_f32(vld1q_f32(p));
						return vextq_f32(t, t, 2);
					};
					for (; i + 4 <= cols; i += 4) {
						float32x4x3_t rgb;
						rgb.val[0] = reverse(sr + i);
						rgb.val[1] = reverse(sg + i);
						rgb.val[2] = reverse(sb + i);
						vst3q_f32(dstRow + (baseCol - i - 3) * 3, rgb);
					}
#endif
					for (; i < cols; ++i) {
						real32 *dst = dstRow + (baseCol - i) * 3;
						dst[0] = sr[i];
						dst[1] = sg[i];
						dst[2] = sb[i];
					}
				}
			} else {
				const real32 *s0 = buffer.ConstPixel_real32(r, area.l, 0);
				for (uint32 i = 0; i < cols; i++) {
					const real32 *px = s0 + (int64_t) i * srcColStep;
					const uint32 outCol = fFlipH ? (fOutW - 1 - (uint32) (area.l + (int32) i))
												 : (uint32) (area.l + (int32) i);
					real32 *d = dstRow + (size_t) outCol * 3;
					d[0] = px[0];
					d[1] = px[srcPlaneStep];
					d[2] = px[2 * srcPlaneStep];
				}
			}
		}
	}

	void PutColStrip(const dng_pixel_buffer &buffer, StripSlot &slot) {
		const dng_rect area = buffer.fArea;
		const int32 srcColStep = buffer.fColStep;
		const int32 srcPlaneStep = buffer.fPlaneStep;
		constexpr int32 kBlock = 16;
		alignas(32) real32 blk[kBlock][kBlock][3];

		for (int32 c0 = area.l; c0 < area.r; c0 += kBlock) {
			const int32 bw = std::min<int32>(kBlock, area.r - c0);
			for (int32 r0 = area.t; r0 < area.b; r0 += kBlock) {
				const int32 bh = std::min<int32>(kBlock, area.b - r0);
#if defined(__aarch64__)
				// Common planar 16x16 block: transpose 4x4 lanes per
				// channel straight into the interleaved destination. Reverse
				// the source rows before the transpose for mirrored output.
				if (srcColStep == 1 && bw == kBlock && bh == kBlock) {
					for (int32 dr = 0; dr < bh; dr += 4) {
						const int32 inRow = r0 + dr + (fFlipH ? 3 : 0);
						const int32 outCol = fFlipH ? (int32) fOutW - r0 - dr - 4 : r0 + dr;
						const real32 *src[4];
						for (int32 i = 0; i < 4; i++)
							src[i] = buffer.ConstPixel_real32(inRow + (fFlipH ? -i : i), c0, 0);
						for (int32 dc = 0; dc < bw; dc += 4) {
							float32x4x3_t rgb[4];
							for (int32 ch = 0; ch < 3; ch++) {
								const int32 offset = dc + ch * srcPlaneStep;
								const auto a = vtrnq_f32(vld1q_f32(src[0] + offset), vld1q_f32(src[1] + offset));
								const auto b = vtrnq_f32(vld1q_f32(src[2] + offset), vld1q_f32(src[3] + offset));
								for (int32 i = 0; i < 2; i++) {
									rgb[i].val[ch] = vcombine_f32(vget_low_f32(a.val[i]), vget_low_f32(b.val[i]));
									rgb[i + 2].val[ch] = vcombine_f32(vget_high_f32(a.val[i]), vget_high_f32(b.val[i]));
								}
							}
							for (int32 i = 0; i < 4; i++) {
								const int32 c = c0 + dc + i;
								const int32 lr = fFlipV ? slot.stripEnd - 1 - c : c - slot.stripStart;
								vst3q_f32(slot.slab.data() + ((size_t) lr * fOutW + outCol) * 3, rgb[i]);
							}
						}
					}
					continue;
				}
#endif
				if (srcColStep == 1) {
					for (int32 dr = 0; dr < bh; dr++) {
						const real32 *sr = buffer.ConstPixel_real32(r0 + dr, c0, 0);
						const real32 *sg = sr + srcPlaneStep;
						const real32 *sb = sg + srcPlaneStep;
						for (int32 dc = 0; dc < bw; dc++) {
							blk[dc][dr][0] = sr[dc];
							blk[dc][dr][1] = sg[dc];
							blk[dc][dr][2] = sb[dc];
						}
					}
				} else {
					for (int32 dr = 0; dr < bh; dr++) {
						const real32 *s0 = buffer.ConstPixel_real32(r0 + dr, c0, 0);
						for (int32 dc = 0; dc < bw; dc++) {
							const real32 *px = s0 + (int64_t) dc * srcColStep;
							blk[dc][dr][0] = px[0];
							blk[dc][dr][1] = px[srcPlaneStep];
							blk[dc][dr][2] = px[2 * srcPlaneStep];
						}
					}
				}
				if (!fFlipH) {
					const size_t runBytes = (size_t) bh * 3 * sizeof(real32);
					for (int32 dc = 0; dc < bw; dc++) {
						const int32 c = c0 + dc;
						const uint32 lr = fFlipV ? (uint32) (slot.stripEnd - 1 - c) : (uint32) (c - slot.stripStart);
						real32 *dst = slot.slab.data() + ((size_t) lr * fOutW + (size_t) r0) * 3;
						std::memcpy(dst, blk[dc], runBytes);
					}
				} else {
					const uint32 outColStart = fOutW - (uint32) r0 - (uint32) bh;
					for (int32 dc = 0; dc < bw; dc++) {
						const int32 c = c0 + dc;
						const uint32 lr = fFlipV ? (uint32) (slot.stripEnd - 1 - c) : (uint32) (c - slot.stripStart);
						real32 *dst = slot.slab.data() + ((size_t) lr * fOutW + outColStart) * 3;
						for (int32 dr = bh - 1; dr >= 0; dr--) {
							dst[0] = blk[dc][dr][0];
							dst[1] = blk[dc][dr][1];
							dst[2] = blk[dc][dr][2];
							dst += 3;
						}
					}
				}
			}
		}
	}

	void PutFallbackUnbuffered(const dng_pixel_buffer &buffer) {
		const dng_rect area = buffer.fArea;
		if (!fFlipD) {
			const uint32 cols = area.W();
			std::vector<real32> rowBuf((size_t) cols * 3);
			for (int32 r = area.t; r < area.b; r++) {
				const uint32 outRow = fFlipV ? (fOutH - 1 - (uint32) r) : (uint32) r;
				for (uint32 i = 0; i < cols; i++) {
					const uint32 idx = fFlipH ? (cols - 1 - i) : i;
					rowBuf[(size_t) idx * 3 + 0] = *buffer.ConstPixel_real32(r, area.l + (int32) i, 0);
					rowBuf[(size_t) idx * 3 + 1] = *buffer.ConstPixel_real32(r, area.l + (int32) i, 1);
					rowBuf[(size_t) idx * 3 + 2] = *buffer.ConstPixel_real32(r, area.l + (int32) i, 2);
				}
				const uint32 outCol0 = fFlipH ? (fOutW - (uint32) area.r) : (uint32) area.l;
				WriteAll(fFd, reinterpret_cast<const uint8_t *>(rowBuf.data()), (size_t) cols * 12,
						 ((uint64_t) outRow * fOutW + outCol0) * 12, fNoSpace);
			}
		} else {
			const uint32 rows = area.H();
			std::vector<real32> runBuf((size_t) rows * 3);
			for (int32 c = area.l; c < area.r; c++) {
				const uint32 outRow = fFlipV ? (fOutH - 1 - (uint32) c) : (uint32) c;
				for (uint32 i = 0; i < rows; i++) {
					const uint32 idx = fFlipH ? (rows - 1 - i) : i;
					runBuf[(size_t) idx * 3 + 0] = *buffer.ConstPixel_real32(area.t + (int32) i, c, 0);
					runBuf[(size_t) idx * 3 + 1] = *buffer.ConstPixel_real32(area.t + (int32) i, c, 1);
					runBuf[(size_t) idx * 3 + 2] = *buffer.ConstPixel_real32(area.t + (int32) i, c, 2);
				}
				const uint32 outCol0 = fFlipH ? (fOutW - (uint32) area.b) : (uint32) area.t;
				WriteAll(fFd, reinterpret_cast<const uint8_t *>(runBuf.data()), (size_t) rows * 12,
						 ((uint64_t) outRow * fOutW + outCol0) * 12, fNoSpace);
			}
		}
	}

	int fFd;
	uint32 fOutW;
	uint32 fOutH;
	bool fFlipD;
	bool fFlipH;
	bool fFlipV;
	uint32 fSlabLines;
	std::atomic<bool> *fNoSpace = nullptr;
	std::vector<StripSlot> fSlots;
};

// dng_host with a reusable fixed worker pool for area tasks (the SDK default is
// single-threaded), multithreaded bit-exact 2x2 Bayer demosaic, Stage 3 Lensfun
// hook execution, and direct pwrite64 strip rendering into the output file.
class FilmHost final : public dng_host {
public:
	FilmHost(dng_memory_allocator *allocator, dng_abort_sniffer *sniffer, uint32 threads)
		: dng_host(allocator, sniffer), fThreads(std::clamp<uint32>(threads, 1, kMaxMPThreads)) {}

	~FilmHost() override { ShutdownPool(); }

	void SetApplyProfileCorrections(bool apply) { fApplyProfileCorrections = apply; }
	void SetRenderThreads(uint32 threads) { fThreads = std::clamp<uint32>(threads, 1, kMaxMPThreads); }

	uint64_t GainUs() const { return fGainUs; }
	void ArmLensfun(const FilmLensfunHooks *hooks) { fLensfun = hooks; }

	void ArmDirectOutput(int outFd, uint32 outW, uint32 outH, const dng_orientation &orientation,
						 uint32 skipCalls, uint64_t heapBudget, FilmNegative *negative = nullptr) {
		fDirectFd = outFd;
		fDirectW = outW;
		fDirectH = outH;
		fDirectOrientation = orientation;
		fDirectSkip = skipCalls;
		fDirectHeapBudget = heapBudget;
		fDirectImage = nullptr;
		fDirectPwrite = nullptr;
		fDirectNegative = negative;
		fDirectNoSpace.store(false, std::memory_order_relaxed);
	}

	void DisarmDirectOutput() {
		fDirectFd = -1;
		fDirectPwrite = nullptr;
		fDirectNegative = nullptr;
	}

	bool DirectOutputUsed(const dng_image *image) const {
		return fDirectImage && fDirectImage == image;
	}

	bool DirectOutputNoSpace() const {
		return fDirectNoSpace.load(std::memory_order_relaxed);
	}

	dng_negative *Make_dng_negative() override {
		return FilmNegative::Make(*this);
	}

	dng_opcode *Make_dng_opcode(uint32 opcodeID, dng_stream &stream) override {
		if (opcodeID == dngOpcode_WarpRectilinear) {
			return new FilmOpcodeWarpRectilinear(stream);
		}
		if (opcodeID == dngOpcode_WarpRectilinear2) {
			return new FilmOpcodeWarpRectilinear2(stream);
		}
		return dng_host::Make_dng_opcode(opcodeID, stream);
	}

	void ApplyOpcodeList(dng_opcode_list &list, dng_negative &negative,
						 AutoPtr<dng_image> &image) override {
		if (!fApplyProfileCorrections) {
			for (uint32 i = list.Count(); i > 0; i--) {
				if (IsLensProfileOpcode(list.Entry(i - 1))) {
					list.Remove(i - 1);
				}
			}
		}
		if (image.Get() && list.Count() >= 2) {
			const auto start = DecodeClock::now();
			if (BayerGainTask::ApplyList(*this, list, negative, image)) {
				fGainUs += DecodeMicros(start, DecodeClock::now());
				return;
			}
		}
		dng_host::ApplyOpcodeList(list, negative, image);
		// BuildStage3Image invokes ApplyOpcodeList on fStage3Image immediately
		// after demosaicing and releasing fStage2Image.
		if (!fLensfun || !image.Get() || image.Get() != negative.Stage3Image()) {
			return;
		}
		if (image->Planes() != 3 || list.Count() != 0) {
			ThrowBadFormat("Stage 3 Lensfun requires 3-plane camera RGB with empty OpcodeList3");
		}
		const dng_rect srcBounds = image->Bounds();
		const dng_rect cropArea = negative.DefaultCropArea();
		if ((cropArea & srcBounds) != cropArea || cropArea.W() < 5 || cropArea.H() < 5) {
			ThrowBadFormat("invalid DefaultCropArea for Stage 3 Lensfun");
		}
		if (fLensfun->has_vignette && fLensfun->vignette_row) {
			LensfunVignetteTask task(*image, negative, *fLensfun);
			PerformAreaTask(task, srcBounds, nullptr);
		}
		if (fLensfun->has_warp && fLensfun->warp_row) {
			AutoPtr<dng_image> dstImage(Make_dng_image(srcBounds, 3, image->PixelType()));
			if (cropArea != srcBounds) {
				if (cropArea.t > srcBounds.t) {
					dstImage->CopyArea(*image, dng_rect(srcBounds.t, srcBounds.l, cropArea.t, srcBounds.r), 0, 3);
				}
				if (cropArea.b < srcBounds.b) {
					dstImage->CopyArea(*image, dng_rect(cropArea.b, srcBounds.l, srcBounds.b, srcBounds.r), 0, 3);
				}
				if (cropArea.l > srcBounds.l) {
					dstImage->CopyArea(*image, dng_rect(cropArea.t, srcBounds.l, cropArea.b, cropArea.l), 0, 3);
				}
				if (cropArea.r < srcBounds.r) {
					dstImage->CopyArea(*image, dng_rect(cropArea.t, cropArea.r, cropArea.b, srcBounds.r), 0, 3);
				}
			}
			LensfunWarpTask task(*image, *dstImage, cropArea, *fLensfun);
			task.Initialize(*this);
			PerformAreaTask(task, cropArea, nullptr);
			image.Reset(dstImage.Release());
		}
	}

	dng_image *Make_dng_image(const dng_rect &bounds, uint32 planes, uint32 pixelType) override {
		if (fDirectFd >= 0) {
			if (fDirectSkip > 0) {
				fDirectSkip--;
			} else if (planes == 3 && pixelType == ttFloat) {
				const int fd = fDirectFd;
				fDirectFd = -1;
				const bool flipD = (-fDirectOrientation).FlipD();
				const dng_point expectedSize(flipD ? (int32) fDirectW : (int32) fDirectH,
											 flipD ? (int32) fDirectH : (int32) fDirectW);
				if (bounds == dng_rect(expectedSize)) {
					const uint64_t rowBytes = std::max<uint64_t>(12ull, (uint64_t) fDirectW * 12ull);
					const uint64_t maxTotalSlab = (fDirectHeapBudget >= 32 * kMiB)
						? std::min<uint64_t>(16 * kMiB, fDirectHeapBudget / 4)
						: 512 * 1024ull;
					const uint64_t perThread = std::max<uint64_t>(rowBytes, maxTotalSlab / std::max<uint32>(1, fThreads));
					uint32 slabLines = (uint32) std::min<uint64_t>(64ull, std::max<uint64_t>(1ull, perThread / rowBytes));
					if (slabLines >= 16) {
						slabLines &= ~7u;
					}
					AutoPtr<DirectPwriteImage> sink(new DirectPwriteImage(
						fd, fDirectW, fDirectH, fDirectOrientation, slabLines, &fDirectNoSpace));
					fDirectImage = sink.Get();
					fDirectPwrite = sink.Get();
					return sink.Release();
				}
			}
		}
		return dng_host::Make_dng_image(bounds, planes, pixelType);
	}

	uint32 PerformAreaTaskThreads() override { return fThreads; }

	void PerformAreaTask(dng_area_task &task, const dng_rect &area,
						 dng_area_task_progress *progress) override {
		const bool isRenderTask = (std::strcmp(task.Name(), "dng_render_task") == 0);
		if (fDirectPwrite &&
			area == fDirectPwrite->Bounds() &&
			(isRenderTask || std::strcmp(task.Name(), "FilmLinearRender") == 0)) {
			bool expected = false;
			if (fPoolBusy.compare_exchange_strong(expected, true, std::memory_order_acquire)) {
				struct BusyGuard {
					std::atomic<bool> &busy;
					~BusyGuard() { busy.store(false, std::memory_order_release); }
				} busyGuard{fPoolBusy};
				PerformDirectRenderTask(task, area, *fDirectPwrite);
				return;
			}
		}

		const dng_point tileSize = task.FindTileSize(area);
		uint32 threads = std::min(fThreads, task.MaxThreads());
		const uint32 tileRows = area.H() == 0 ? 0 : (area.H() + tileSize.v - 1) / tileSize.v;
		const uint32 tileCols = area.W() == 0 ? 0 : (area.W() + tileSize.h - 1) / tileSize.h;
		const bool splitCols = (tileRows < threads && tileCols > tileRows);
		const uint32 axisTiles = splitCols ? tileCols : tileRows;
		threads = std::min(threads, axisTiles);
		bool expected = false;
		if (threads <= 1 || (uint64_t) area.W() * area.H() < 2ull * task.MinTaskArea() ||
			!fPoolBusy.compare_exchange_strong(expected, true, std::memory_order_acquire)) {
			if (isRenderTask && fDirectNegative && progress == nullptr) {
				task.Start(1, area, tileSize, &Allocator(), Sniffer());
				TaskFinishGuard finishGuard(task, 1);
				FastRenderProfileGuard profileGuard(fDirectNegative);
				task.ProcessOnThread(0, area, tileSize, Sniffer(), nullptr);
				profileGuard.Clear();
				finishGuard.Finish();
				return;
			}
			dng_area_task::Perform(task, area, &Allocator(), Sniffer(), progress);
			return;
		}
		struct BusyGuard {
			std::atomic<bool> &busy;
			~BusyGuard() { busy.store(false, std::memory_order_release); }
		} busyGuard{fPoolBusy};

		EnsurePool(threads - 1);
		std::vector<std::exception_ptr> errors(threads);
		// Keep the original tile grid. For repeated patterns crossing this
		// area retain the SDK's original per-thread partitions, since a new
		// interior boundary can otherwise shift the tile origin.
		const auto contains = [&](const dng_rect &tile) {
			return tile.IsEmpty() || (tile & area) == area;
		};
		const bool uniform = contains(task.RepeatingTile1()) && contains(task.RepeatingTile2()) &&
			contains(task.RepeatingTile3());
		const uint32 count = uniform ? axisTiles : threads;
		std::vector<dng_rect> bands(count);
		for (uint32 i = 0; i < count; i++) {
			dng_rect band = area;
			if (!splitCols) {
				band.t = area.t + (int32) ((uint64_t) tileRows * i / count) * tileSize.v;
				band.b = std::min<int32>(area.b, area.t + (int32) ((uint64_t) tileRows * (i + 1) / count) * tileSize.v);
			} else {
				band.l = area.l + (int32) ((uint64_t) tileCols * i / count) * tileSize.h;
				band.r = std::min<int32>(area.r, area.l + (int32) ((uint64_t) tileCols * (i + 1) / count) * tileSize.h);
			}
			bands[i] = band;
		}
		fNextStrip.store(0, std::memory_order_relaxed);

		task.Start(threads, area, tileSize, &Allocator(), Sniffer());
		TaskFinishGuard finishGuard(task, threads);
		FastRenderProfileGuard profileGuard(isRenderTask ? fDirectNegative : nullptr);
		{
			std::lock_guard<std::mutex> lock(fPoolMutex);
			fJob.task = &task;
			fJob.bands = bands.data();
			fJob.bandCount = (uint32) bands.size();
			fJob.tileSize = tileSize;
			fJob.sniffer = Sniffer();
			fJob.errors = errors.data();
			fJob.directImg = nullptr;
			fJob.slabLines = 0;
			fJob.activeThreads = threads;
			fJob.remaining = threads - 1;
			fJob.generation++;
		}
		fPoolCv.notify_all();

		// The calling thread participates in the same queue as the pool.
		try {
			ExecuteBands(0, task, bands.data(), count, tileSize, Sniffer());
		} catch (...) {
			errors[0] = std::current_exception();
		}

		{
			std::unique_lock<std::mutex> lock(fPoolMutex);
			fPoolDoneCv.wait(lock, [&] { return fJob.remaining == 0; });
			fJob.task = nullptr;
		}
		profileGuard.Clear();
		finishGuard.Finish();
		for (auto &e : errors) {
			if (e) {
				std::rethrow_exception(e);
			}
		}
	}

private:
	struct TaskFinishGuard {
		dng_area_task &task;
		uint32 threads;
		bool finished = false;
		TaskFinishGuard(dng_area_task &t, uint32 n) : task(t), threads(n) {}
		void Finish() {
			if (!finished) {
				finished = true;
				task.Finish(threads);
			}
		}
		~TaskFinishGuard() {
			if (!finished) {
				finished = true;
				try {
					task.Finish(threads);
				} catch (...) {
				}
			}
		}
	};

	struct FastRenderProfileGuard {
		FilmNegative *neg = nullptr;
		explicit FastRenderProfileGuard(FilmNegative *n) : neg(n) {
			if (neg) {
				neg->PrepareFastRenderProfile(dng_camera_profile_id());
			}
		}
		void Clear() {
			if (neg) {
				neg->ClearFastRenderProfile();
				neg = nullptr;
			}
		}
		~FastRenderProfileGuard() { Clear(); }
	};

	struct PoolJob {
		dng_area_task *task = nullptr;
		const dng_rect *bands = nullptr;
		uint32 bandCount = 0;
		dng_point tileSize;
		dng_abort_sniffer *sniffer = nullptr;
		std::exception_ptr *errors = nullptr;
		DirectPwriteImage *directImg = nullptr;
		uint32 slabLines = 0;
		uint32 activeThreads = 0;
		uint32 remaining = 0;
		uint64_t generation = 0;
	};

	// Render strips own disjoint output ranges and each worker owns its
	// scratch slot. Claiming work lazily avoids a slow core holding up the
	// whole image. Both job types are serialized by fPoolBusy.
	std::atomic<uint32> fNextStrip{0};
	void ExecuteBands(uint32 tid, dng_area_task &task, const dng_rect *bands,
					  uint32 count, const dng_point &tileSize, dng_abort_sniffer *sniffer) {
		while (true) {
			const uint32 next = fNextStrip.fetch_add(1, std::memory_order_relaxed);
			if (next >= count) return;
			task.ProcessOnThread(tid, bands[next], tileSize, sniffer, nullptr);
		}
	}

	void ExecuteDirectStrips(uint32 tid, dng_area_task &task, const dng_rect &area,
							const dng_point &tileSize, dng_abort_sniffer *sniffer,
							DirectPwriteImage &direct, uint32 slabLines) {
		const bool flip = direct.FlipD();
		const int32 first = flip ? area.l : area.t;
		const int32 end = flip ? area.r : area.b;
		const int32 step = flip ? tileSize.v : tileSize.h;
		const int32 across = flip ? area.b : area.r;
		while (true) {
			const uint32 offset = fNextStrip.fetch_add(slabLines, std::memory_order_relaxed);
			if (offset >= (uint32) (end - first)) break;
			const int32 start = first + (int32) offset;
			const int32 stop = std::min(end, start + (int32) slabLines);
			DirectPwriteImage::StripGuard strip(direct, tid, start, stop);
			for (int32 i = flip ? area.t : area.l; i < across; i += step) {
				const int32 j = std::min(across, i + step);
				dng_abort_sniffer::SniffForAbort(sniffer);
				task.Process(tid, flip ? dng_rect(i, start, j, stop) : dng_rect(start, i, stop, j), sniffer);
			}
			strip.Flush();
		}
	}

	void PerformDirectRenderTask(dng_area_task &task, const dng_rect &area, DirectPwriteImage &direct) {
		dng_point tileSize = task.FindTileSize(area);
		const bool flipD = direct.FlipD();
		const uint32 axisLen = flipD ? area.W() : area.H();
		const uint32 tileLimit = (uint32) std::max<int32>(1, flipD ? tileSize.h : tileSize.v);
		const uint32 slab = std::max<uint32>(1, std::min<uint32>(direct.SlabLines(), std::min<uint32>(axisLen, tileLimit)));
		// Keep tile area around ~65k pixels (<=768 KiB per buffer, well below kSpillThreshold)
		// so dng_render_task::ProcessArea is not invoked 8x more frequently on narrow strips.
		constexpr uint32 kTargetTilePixels = 65536u;
		if (flipD) {
			tileSize.h = (int32) slab;
			const uint32 targetV = std::min<uint32>(2048u, std::max<uint32>((uint32) tileSize.v, kTargetTilePixels / slab));
			tileSize.v = (int32) std::min<uint32>(area.H(), targetV);
		} else {
			tileSize.v = (int32) slab;
			const uint32 targetH = std::min<uint32>(2048u, std::max<uint32>((uint32) tileSize.h, kTargetTilePixels / slab));
			tileSize.h = (int32) std::min<uint32>(area.W(), targetH);
		}
		const uint32 totalStrips = (axisLen + slab - 1) / slab;
		uint32 threads = std::min(fThreads, std::min(task.MaxThreads(), std::max<uint32>(1, totalStrips)));
		if ((uint64_t) area.W() * area.H() < 2ull * task.MinTaskArea()) {
			threads = 1;
		}

		direct.PrepareThreads(threads);
		fNextStrip.store(0, std::memory_order_relaxed);
		if (threads <= 1) {
			task.Start(1, area, tileSize, &Allocator(), Sniffer());
			TaskFinishGuard finishGuard(task, 1);
			FastRenderProfileGuard profileGuard(std::strcmp(task.Name(), "dng_render_task") == 0 ? fDirectNegative : nullptr);
			ExecuteDirectStrips(0, task, area, tileSize, Sniffer(), direct, slab);
			profileGuard.Clear();
			finishGuard.Finish();
			return;
		}

		EnsurePool(threads - 1);
		std::vector<std::exception_ptr> errors(threads);
		std::vector<dng_rect> bands(threads, area);

		task.Start(threads, area, tileSize, &Allocator(), Sniffer());
		TaskFinishGuard finishGuard(task, threads);
		FastRenderProfileGuard profileGuard(std::strcmp(task.Name(), "dng_render_task") == 0 ? fDirectNegative : nullptr);
		{
			std::lock_guard<std::mutex> lock(fPoolMutex);
			fJob.task = &task;
			fJob.bands = bands.data();
			fJob.bandCount = (uint32) bands.size();
			fJob.tileSize = tileSize;
			fJob.sniffer = Sniffer();
			fJob.errors = errors.data();
			fJob.directImg = &direct;
			fJob.slabLines = slab;
			fJob.activeThreads = threads;
			fJob.remaining = threads - 1;
			fJob.generation++;
		}
		fPoolCv.notify_all();

		try {
			ExecuteDirectStrips(0, task, bands[0], tileSize, Sniffer(), direct, slab);
		} catch (...) {
			errors[0] = std::current_exception();
		}

		{
			std::unique_lock<std::mutex> lock(fPoolMutex);
			fPoolDoneCv.wait(lock, [&] { return fJob.remaining == 0; });
			fJob.task = nullptr;
			fJob.directImg = nullptr;
		}
		profileGuard.Clear();
		finishGuard.Finish();
		for (auto &e : errors) {
			if (e) {
				std::rethrow_exception(e);
			}
		}
	}

	void EnsurePool(uint32 neededWorkers) {
		while (fWorkers.size() < neededWorkers) {
			const uint32 workerIdx = (uint32) fWorkers.size() + 1;  // thread index 1..N-1
			const uint64_t initialGen = fJob.generation;
			fWorkers.emplace_back([this, workerIdx, initialGen] {
				uint64_t seenGen = initialGen;
				while (true) {
					dng_area_task *task = nullptr;
					const dng_rect *bands = nullptr;
					uint32 count = 0;
					dng_point tileSize;
					dng_abort_sniffer *sniffer = nullptr;
					std::exception_ptr *errors = nullptr;
					DirectPwriteImage *directImg = nullptr;
					uint32 slabLines = 0;
					bool run = false;
					{
						std::unique_lock<std::mutex> lock(fPoolMutex);
						fPoolCv.wait(lock, [&] { return fPoolStop || fJob.generation != seenGen; });
						if (fPoolStop) return;
						seenGen = fJob.generation;
						if (workerIdx < fJob.activeThreads && fJob.task) {
							task = fJob.task;
							bands = fJob.bands;
							count = fJob.bandCount;
							tileSize = fJob.tileSize;
							sniffer = fJob.sniffer;
							errors = fJob.errors;
							directImg = fJob.directImg;
							slabLines = fJob.slabLines;
							run = true;
						}
					}
					if (run) {
						try {
							if (directImg) {
								ExecuteDirectStrips(workerIdx, *task, bands[workerIdx], tileSize, sniffer, *directImg, slabLines);
							} else {
								ExecuteBands(workerIdx, *task, bands, count, tileSize, sniffer);
							}
						} catch (...) {
							errors[workerIdx] = std::current_exception();
						}
						std::lock_guard<std::mutex> lock(fPoolMutex);
						if (--fJob.remaining == 0) {
							fPoolDoneCv.notify_one();
						}
					}
				}
			});
		}
	}

	void ShutdownPool() {
		if (fWorkers.empty()) return;
		{
			std::lock_guard<std::mutex> lock(fPoolMutex);
			fPoolStop = true;
		}
		fPoolCv.notify_all();
		for (auto &w : fWorkers) {
			if (w.joinable()) w.join();
		}
		fWorkers.clear();
	}

	uint32 fThreads;
	bool fApplyProfileCorrections = true;
	const FilmLensfunHooks *fLensfun = nullptr;
	int fDirectFd = -1;
	uint32 fDirectW = 0;
	uint32 fDirectH = 0;
	dng_orientation fDirectOrientation;
	uint32 fDirectSkip = 0;
	uint64_t fDirectHeapBudget = 0;
	const dng_image *fDirectImage = nullptr;
	DirectPwriteImage *fDirectPwrite = nullptr;
	FilmNegative *fDirectNegative = nullptr;
	uint64_t fGainUs = 0;
	std::atomic<bool> fDirectNoSpace{false};
	std::atomic<bool> fPoolBusy{false};
	std::mutex fPoolMutex;
	std::condition_variable fPoolCv;
	std::condition_variable fPoolDoneCv;
	bool fPoolStop = false;
	PoolJob fJob;
	std::vector<std::thread> fWorkers;
};

void SetMessage(FilmDngInfo *info, const char *text) {
	if (!info) return;
	std::snprintf(info->message, sizeof(info->message), "%s", text ? text : "");
}

int32_t MapDngError(dng_error_code code, const BudgetAllocator *alloc) {
	switch (code) {
	case dng_error_user_canceled:
		return kCancelled;
	case dng_error_memory:
		if (alloc && alloc->noSpace()) return kNoSpace;
		if (alloc && alloc->diskFailed()) return kDiskBudget;
		return kMemoryBudget;
	case dng_error_bad_format:
	case dng_error_end_of_file:
	case dng_error_file_is_damaged:
	case dng_error_matrix_math:
	case dng_error_overflow:
	case dng_error_jxl_decoder:
		return kInvalidInput;
	case dng_error_open_file:
	case dng_error_read_file:
	case dng_error_write_file:
		return kIoError;
	case dng_error_unsupported_dng:
	case dng_error_not_yet_implemented:
		return kUnsupported;
	default:
		return kInternal;
	}
}

bool RectilinearHasDistinctPlanes(const dng_warp_params_rectilinear &p) {
	if (p.fPlanes <= 1) return false;
	for (uint32 plane = 1; plane < p.fPlanes; plane++) {
		for (uint32 i = 0; i < dng_warp_params_radial::kMaxTerms; i++) {
			if (p.fRadParams.fData[plane][i] != p.fRadParams.fData[0][i]) return true;
		}
		if (p.fRadParams.fValidRange[plane][0] != p.fRadParams.fValidRange[0][0] ||
			p.fRadParams.fValidRange[plane][1] != p.fRadParams.fValidRange[0][1]) {
			return true;
		}
		if (p.fTanParams[plane].Count() != p.fTanParams[0].Count()) return true;
		for (uint32 i = 0; i < p.fTanParams[plane].Count(); i++) {
			if (p.fTanParams[plane][i] != p.fTanParams[0][i]) return true;
		}
	}
	return false;
}

bool FisheyeHasDistinctPlanes(dng_host &host, const dng_opcode_WarpFisheye &op) {
	dng_memory_stream mem(host.Allocator());
	mem.SetBigEndian();
	op.PutData(mem);
	mem.SetReadPosition(0);
	const uint32 bytes = mem.Get_uint32();
	const uint32 planes = mem.Get_uint32();
	if (planes <= 1 || bytes != 4 + 32 * planes + 16) return false;
	double ref[4];
	for (uint32 i = 0; i < 4; i++) ref[i] = mem.Get_real64();
	for (uint32 plane = 1; plane < planes; plane++) {
		for (uint32 i = 0; i < 4; i++) {
			if (mem.Get_real64() != ref[i]) return true;
		}
	}
	return false;
}

bool GainMapHasEffect(const dng_gain_map &gm) {
	const uint32 rows = (uint32) std::max<int32>(0, gm.Points().v);
	const uint32 cols = (uint32) std::max<int32>(0, gm.Points().h);
	const uint32 planes = gm.Planes();
	for (uint32 r = 0; r < rows; r++) {
		for (uint32 c = 0; c < cols; c++) {
			for (uint32 p = 0; p < planes; p++) {
				if (gm.Entry(r, c, p) != 1.0f) return true;
			}
		}
	}
	return false;
}

uint32_t StageWarpFlag(uint32 stage) {
	if (stage == 1) return kOptStage1Warp;
	if (stage == 2) return kOptStage2Warp;
	if (stage == 3) return kOptStage3Warp;
	return 0;
}

void InspectOpcodeList(dng_host &host, dng_stream &stream, const dng_negative &negative,
					   uint32 stage, uint32 byteCount, uint64 streamOffset,
					   bool applyProfileCorrections, uint32_t &flags) {
	if (byteCount == 0) return;
	flags |= kOptHasOpcodeTag;
	dng_opcode_list list(stage);
	list.Parse(host, stream, byteCount, streamOffset);
	bool prevOptionalWarp2 = false;
	for (uint32 i = 0; i < list.Count(); i++) {
		const dng_opcode &op = list.Entry(i);
		const uint32 id = op.OpcodeID();
		if (prevOptionalWarp2 && (id == dngOpcode_WarpRectilinear || id == dngOpcode_WarpFisheye)) {
			continue;
		}
		if (op.MinVersion() > dngVersion_Current && op.WasReadFromStream()) {
			if (!op.Optional()) {
				throw CallbackError{kUnsupportedOpcode};
			}
			if (applyProfileCorrections) {
				flags |= kOptOptionalSkipped;
			}
			continue;
		}
		if (dynamic_cast<const dng_opcode_Unknown *>(&op)) {
			if (!op.Optional()) {
				throw CallbackError{kUnsupportedOpcode};
			}
			if (applyProfileCorrections) {
				flags |= kOptOptionalSkipped;
			}
			continue;
		}
		if (!op.IsValidForNegative(negative)) {
			ThrowBadFormat("invalid opcode for negative");
		}
		if (op.IsNOP()) {
			continue;
		}
		prevOptionalWarp2 = (op.Optional() && id == dngOpcode_WarpRectilinear2);
		if (!applyProfileCorrections && IsLensProfileOpcode(op)) {
			continue;
		}

		if (const auto *rect = dynamic_cast<const dng_opcode_BaseWarpRectilinear *>(&op)) {
			flags |= StageWarpFlag(stage);
			const dng_warp_params_rectilinear &p = rect->Params();
			if (p.fPlanes <= 1) {
				flags |= kOptEmbeddedDistortion;
			} else {
				const uint32 refPlane = p.fPlanes >= 3 ? 1u : 0u;
				if (!p.IsNOP(refPlane)) {
					flags |= kOptEmbeddedDistortion;
				}
				if (RectilinearHasDistinctPlanes(p)) {
					flags |= kOptEmbeddedTca;
				}
			}
		} else if (const auto *fish = dynamic_cast<const dng_opcode_WarpFisheye *>(&op)) {
			flags |= StageWarpFlag(stage) | kOptEmbeddedDistortion;
			if (FisheyeHasDistinctPlanes(host, *fish)) {
				flags |= kOptEmbeddedTca;
			}
		} else if (dynamic_cast<const dng_opcode_FixVignetteRadial *>(&op)) {
			flags |= kOptEmbeddedVignetting;
		} else if (const auto *gm = dynamic_cast<const dng_opcode_GainMap *>(&op)) {
			if (GainMapHasEffect(gm->GainMap())) {
				flags |= kOptEmbeddedVignetting;
			}
		} else if (dynamic_cast<const dng_filter_opcode *>(&op)) {
			flags |= StageWarpFlag(stage);
		}
	}
}

void FillInfo(dng_host &host, dng_stream &stream, dng_info &info, dng_negative &negative,
			  bool applyProfileCorrections, FilmDngInfo *out) {
	const dng_ifd &raw = *info.fIFD[info.fMainIndex];
	out->encoded_width = raw.fImageWidth;
	out->encoded_height = raw.fImageLength;
	out->compression = raw.fCompression;
	out->bits_per_sample = raw.fBitsPerSample[0];
	out->sample_format = raw.fSampleFormat[0];
	out->is_cfa = raw.fPhotometricInterpretation == piCFA ? 1 : 0;
	out->color_planes = negative.ColorChannels();
	out->dng_version = info.fShared->fDNGVersion;

	dng_rect active(raw.fImageLength, raw.fImageWidth);
	if (const dng_linearization_info *lin = negative.GetLinearizationInfo()) {
		active = lin->fActiveArea;
	}
	out->active_x = active.l;
	out->active_y = active.t;
	out->active_w = active.W();
	out->active_h = active.H();
	// DefaultCropArea() is relative to ActiveArea (0, 0) in Stage 3 coordinates.
	const dng_rect crop = negative.DefaultCropArea();
	out->crop_x = crop.l;
	out->crop_y = crop.t;
	out->crop_w = crop.W();
	out->crop_h = crop.H();

	const dng_orientation orientation = negative.Orientation();
	out->orientation = orientation.GetTIFF();
	const uint32 fw = negative.DefaultFinalWidth();
	const uint32 fh = negative.DefaultFinalHeight();
	if (orientation.FlipD()) {
		out->width = fh;
		out->height = fw;
	} else {
		out->width = fw;
		out->height = fh;
	}

	uint32_t flags = 0;
	if (negative.DefaultScaleH().As_real64() != 1.0 ||
		negative.DefaultScaleV().As_real64() != 1.0 ||
		negative.BestQualityScale().As_real64() != 1.0) {
		flags |= kOptNonUnitScale;
	}
	if (negative.HasProfileGainTableMap()) {
		flags |= kOptHasProfileGainTable;
	}

	dng_camera_profile profile;
	const bool hasProfile = negative.GetProfileByID(dng_camera_profile_id(), profile);
	out->has_forward_matrix = hasProfile && profile.ForwardMatrix1().NotEmpty() ? 1 : 0;
	if (hasProfile) {
		if (profile.ToneCurve().IsValid() && !profile.ToneCurve().IsNull()) {
			flags |= kOptStrippedToneCurve;
		}
		if (profile.HasProfileGainTableMap()) {
			flags |= kOptHasProfileGainTable;
		}
	}

	InspectOpcodeList(host, stream, negative, 1, raw.fOpcodeList1Count, raw.fOpcodeList1Offset, applyProfileCorrections, flags);
	InspectOpcodeList(host, stream, negative, 2, raw.fOpcodeList2Count, raw.fOpcodeList2Offset, applyProfileCorrections, flags);
	InspectOpcodeList(host, stream, negative, 3, raw.fOpcodeList3Count, raw.fOpcodeList3Offset, applyProfileCorrections, flags);
	out->optical_flags = flags;
	out->baseline_exposure = negative.TotalBaselineExposure(dng_camera_profile_id());
}

// The SDK clamps ordinary profiles both at the exposure ramp and at the
// final RGB matrix. For a linear render we can apply positive exposure last.
// Reserve two stops for the matrix (the largest positive row sum of
// ProPhoto -> linear sRGB is < 2.04). The SDK's final 1D table clamps its
// input only, so a linear ramp restores both factors in the same tile pass.
class LinearSrgbHeadroom final : public dng_space_sRGB_Linear {
public:
	explicit LinearSrgbHeadroom(real64 gain) : restore_(0.25 / gain, 0.0, 0.0, true) {
		fMatrixFromPCS.Scale(0.25);
		fMatrixToPCS.Scale(4.0);
	}

	const dng_1d_function &GammaFunction() const override { return restore_; }

private:
	dng_function_exposure_ramp restore_;
};

real64 DeferredExposure(const dng_negative &negative, const dng_render &render) {
	const auto &id = render.CameraProfileID();
	// Match dng_render_task::Start, including profile offset and any gain
	// already applied during stage 3. Negative EV uses a non-linear shoulder.
	const real64 ev = negative.TotalBaselineExposure(id)
					- std::log(negative.Stage3Gain()) / std::log(2.0);
	if (!std::isfinite(ev)) ThrowBadFormat("Invalid DNG baseline exposure");
	if (ev <= 0.0 || negative.IsOutputReferred()) return 0.0;
	dng_camera_profile profile;
	// HDR profiles have native overrange. Look/RGB tables follow exposure, so
	// moving exposure past them would change the profile's rendering.
	if (negative.GetProfileByID(id, profile) &&
		(profile.IsHDR() || profile.HasLookTable() || profile.HasMaskedRGBTables())) {
		return 0.0;
	}
	if (std::exp2(ev) > std::numeric_limits<real32>::max() / 4.0) {
		ThrowBadFormat("DNG baseline exposure exceeds float range");
	}
	return ev;
}

// The film engine applies its own tone response; drop profile tone curves so
// dng_render keeps scene-linear values (identity curve set by the caller).
void StripProfileToneCurves(dng_negative &negative) {
	const uint32 count = negative.ProfileCount();
	if (count == 0) return;
	dng_tone_curve invalid;
	invalid.SetInvalid();
	std::vector<std::unique_ptr<dng_camera_profile>> copies;
	for (uint32 i = 0; i < count; i++) {
		copies.emplace_back(new dng_camera_profile(negative.ProfileByIndex(i)));
		copies.back()->SetToneCurve(invalid);
	}
	negative.ClearProfiles();
	for (auto &copy : copies) {
		AutoPtr<dng_camera_profile> owned(copy.release());
		negative.AddProfile(owned);
	}
}

struct SnifferFlagGuard {
	CancelSniffer &sniffer;
	SnifferFlagGuard(CancelSniffer &s, const uint8_t *flag) : sniffer(s) { sniffer.SetFlag(flag); }
	~SnifferFlagGuard() { sniffer.SetFlag(nullptr); }
};

struct DirectOutputGuard {
	FilmHost &host;
	explicit DirectOutputGuard(FilmHost &h) : host(h) {}
	~DirectOutputGuard() { host.DisarmDirectOutput(); }
};

}  // namespace

// Private to the opened handle. Keep the existing FilmDngInfo ABI intact.
struct FilmDngTiming {
	uint64_t readUs, linearizeUs, developUs, renderUs, outputUs, gainUs, slabWriteUs, direct;
};

struct FilmDngHandle {
	FilmDngTiming timing{};
	BudgetAllocator allocator;
	CancelSniffer sniffer;
	FilmHost host;
	std::unique_ptr<MappedDngInput> input;
	dng_info info;
	AutoPtr<dng_negative> negative;
	FilmDngInfo parsedInfo{};
	bool applyProfileCorrections = true;
	bool consumed = false;

	FilmDngHandle(std::string dir, uint64_t heapBudget, uint64_t diskBudget,
				  uint32_t threads, bool applyCorrections)
		: allocator(std::move(dir), heapBudget, diskBudget),
		  sniffer(nullptr),
		  host(&allocator, &sniffer, threads),
		  applyProfileCorrections(applyCorrections) {
		host.SetSaveDNGVersion(0);
		host.SetSaveLinearDNG(false);
		host.SetKeepOriginalFile(false);
		host.SetApplyProfileCorrections(applyCorrections);
	}
};

namespace {

int32_t ParseIntoHandle(FilmDngHandle &h, const char *path, const uint8_t *cancel, FilmDngInfo *out) {
	std::memset(out, 0, sizeof(*out));
	EnsureSdkInitialized();
	SnifferFlagGuard flagGuard(h.sniffer, cancel);
	try {
		h.input = std::make_unique<MappedDngInput>(path);
		dng_stream &stream = h.input->Stream();
		h.info.Parse(h.host, stream);
		h.info.PostParse(h.host);
		if (!h.info.IsValidDNG()) {
			SetMessage(out, "not a valid DNG");
			return kInvalidInput;
		}
		h.negative.Reset(h.host.Make_dng_negative());
		h.negative->Parse(h.host, stream, h.info);
		h.negative->PostParse(h.host, stream, h.info);
		FillInfo(h.host, stream, h.info, *h.negative, h.applyProfileCorrections, out);
		h.parsedInfo = *out;
		return kOk;
	} catch (const CallbackError &ce) {
		SetMessage(out, ce.status == kUnsupportedOpcode ? "unsupported_opcode" : "lensfun_callback");
		return ce.status;
	} catch (const dng_exception &e) {
		SetMessage(out, "dng_exception");
		return MapDngError(e.ErrorCode(), &h.allocator);
	} catch (const std::bad_alloc &) {
		SetMessage(out, "bad_alloc");
		return kMemoryBudget;
	} catch (const std::exception &e) {
		SetMessage(out, e.what());
		return kInternal;
	} catch (...) {
		SetMessage(out, "unknown exception");
		return kInternal;
	}
}

int32_t DecodeOpenedHandle(FilmDngHandle &h, int outFd, const char *scratchDir,
						   uint64_t heapBudget, uint64_t diskBudget,
						   const uint8_t *cancel, const FilmLensfunHooks *lensfun,
						   FilmDngInfo *out) {
	*out = h.parsedInfo;
	if (h.consumed || !h.input || !h.negative.Get()) {
		SetMessage(out, "invalid or already consumed handle");
		return kInternal;
	}
	h.consumed = true;
	h.allocator.Configure(scratchDir ? scratchDir : ".", heapBudget, diskBudget);
	SnifferFlagGuard flagGuard(h.sniffer, cancel);
	std::atomic<bool> noSpaceWrite{false};
	try {
		struct stat outputStat {};
		if (fstat(outFd, &outputStat) != 0 || outputStat.st_size <= 0 ||
			outputStat.st_size % 12 != 0 ||
			(uint64_t) outputStat.st_size / 12 != (uint64_t) out->width * out->height ||
			(uint64_t) outputStat.st_size > std::numeric_limits<size_t>::max()) {
			return kIoError;
		}

		dng_stream &stream = h.input->Stream();
		h.host.ArmLensfun(h.applyProfileCorrections ? lensfun : nullptr);
		auto last = DecodeClock::now();
		const auto lap = [&last]() {
			const auto now = DecodeClock::now();
			const auto us = DecodeMicros(last, now);
			last = now;
			return us;
		};
		h.negative->ReadStage1Image(h.host, stream, h.info);
		h.negative->ClearRawImage();
		// Release the input mmap as soon as Stage 1 pixels have been read.
		h.input.reset();
		h.timing.readUs = lap();
		h.negative->BuildStage2Image(h.host);
		h.negative->ClearStage1Image();
		h.timing.linearizeUs = lap();
		h.negative->BuildStage3Image(h.host);
		h.timing.developUs = lap();
		h.timing.gainUs = h.host.GainUs();
		h.host.ArmLensfun(nullptr);
		h.negative->ClearTransparencyMask();
		StripProfileToneCurves(*h.negative);

		const dng_orientation orientation = h.negative->Orientation();
		const dng_point finalSize((int32) h.negative->DefaultFinalHeight(),
								  (int32) h.negative->DefaultFinalWidth());
		const uint32 skip = (h.negative->DefaultCropArea().Size() != finalSize) ? 1u : 0u;
		h.host.ArmDirectOutput(outFd, out->width, out->height, orientation, skip, heapBudget,
							   dynamic_cast<FilmNegative *>(h.negative.Get()));

		AutoPtr<dng_image> image;
		{
			DirectOutputGuard directGuard(h.host);
			dng_render render(h.host, *h.negative);
			std::unique_ptr<LinearSrgbHeadroom> headroom;
			const real64 deferred = DeferredExposure(*h.negative, render);
			if (deferred > 0.0) {
				headroom.reset(new LinearSrgbHeadroom(std::exp2(deferred)));
				render.SetExposure(-deferred);
				render.SetFinalSpace(*headroom);
			} else {
				render.SetFinalSpace(dng_space_sRGB_Linear::Get());
			}
			render.SetFinalPixelType(ttFloat);
			render.SetToneCurve(dng_1d_identity::Get());
			render.SetShadows(0.0);
			image.Reset(FilmLinearRenderTask::Render(h.host, *h.negative, render));
		}
		h.negative.Reset();  // release stage 3 before any fallback write

		if (h.host.DirectOutputUsed(image.Get())) {
			h.timing.direct = 1;
			h.timing.slabWriteUs = static_cast<DirectPwriteImage *>(image.Get())->SlabWriteUs();
			image.Reset();
			h.timing.renderUs = lap();
			out->heap_peak_bytes = h.allocator.heapPeak();
			out->disk_peak_bytes = h.allocator.diskPeak();
			return kOk;
		}

		h.timing.renderUs = lap();
		image->Rotate(orientation);
		const dng_rect bounds = image->Bounds();
		if ((uint32_t) bounds.W() != out->width || (uint32_t) bounds.H() != out->height) {
			Throw_dng_error(dng_error_unknown, nullptr, "render size mismatch");
		}
		const uint32 w = bounds.W();
		const uint32 planes = image->Planes();
		const uint32 band = 64;
		std::vector<real32> planar((size_t) w * band * 3);
		std::vector<uint8_t> rgb((size_t) w * band * 12);
		for (int32 y = bounds.t; y < bounds.b; y += band) {
			dng_abort_sniffer::SniffForAbort(&h.sniffer);
			const uint32 rows = std::min<uint32>(band, bounds.b - y);
			dng_pixel_buffer buffer(dng_rect(y, bounds.l, y + rows, bounds.r), 0, 3, ttFloat,
									pcPlanar, planar.data());
			if (planes == 1) {
				buffer.fPlanes = 1;
				image->Get(buffer, dng_image::edge_none);
				std::memcpy(planar.data() + (size_t) w * rows, planar.data(), (size_t) w * rows * 4);
				std::memcpy(planar.data() + (size_t) w * rows * 2, planar.data(), (size_t) w * rows * 4);
			} else {
				image->Get(buffer, dng_image::edge_none);
			}
			const size_t planeStride = (size_t) buffer.fPlaneStep;
			const size_t rowStride = (size_t) buffer.fRowStep;
			uint8_t *dst = rgb.data();
			for (uint32 r = 0; r < rows; r++) {
				const real32 *p0 = planar.data() + r * rowStride;
				for (uint32 x = 0; x < w; x++) {
					const real32 px[3] = {p0[x], p0[x + planeStride], p0[x + 2 * planeStride]};
					std::memcpy(dst, px, 12);  // little-endian targets only
					dst += 12;
				}
			}
			WriteAll(outFd, rgb.data(), (size_t) w * rows * 12,
					 (uint64_t) (y - bounds.t) * w * 12, &noSpaceWrite);
		}
		h.timing.outputUs = lap();
		out->heap_peak_bytes = h.allocator.heapPeak();
		out->disk_peak_bytes = h.allocator.diskPeak();
		return kOk;
	} catch (const CallbackError &ce) {
		h.host.ArmLensfun(nullptr);
		SetMessage(out, ce.status == kUnsupportedOpcode ? "unsupported_opcode" : "lensfun_callback");
		return ce.status;
	} catch (const dng_exception &e) {
		h.host.ArmLensfun(nullptr);
		SetMessage(out, "dng_exception");
		if (noSpaceWrite.load(std::memory_order_relaxed) || h.host.DirectOutputNoSpace()) {
			return kNoSpace;
		}
		return MapDngError(e.ErrorCode(), &h.allocator);
	} catch (const std::bad_alloc &) {
		h.host.ArmLensfun(nullptr);
		SetMessage(out, "bad_alloc");
		return kMemoryBudget;
	} catch (const std::exception &e) {
		h.host.ArmLensfun(nullptr);
		SetMessage(out, e.what());
		return kInternal;
	} catch (...) {
		h.host.ArmLensfun(nullptr);
		SetMessage(out, "unknown exception");
		return kInternal;
	}
}

}  // namespace

// Metadata-only parse. Never reads pixel data.
FILM_EXPORT int32_t film_dng_sdk_probe(const char *path, uint32_t apply_profile_corrections, FilmDngInfo *out) {
	if (!path || !out) return kInternal;
	try {
		FilmDngHandle handle(".", 64 * kMiB, 0, 1, apply_profile_corrections != 0);
		return ParseIntoHandle(handle, path, nullptr, out);
	} catch (const std::bad_alloc &) {
		SetMessage(out, "bad_alloc");
		return kMemoryBudget;
	} catch (...) {
		SetMessage(out, "unknown exception");
		return kInternal;
	}
}

// Single-parse open: parses TIFF/IFD/XMP/negative/opcodes once and returns a handle
// that can be passed directly to film_dng_sdk_decode_opened without re-parsing.
FILM_EXPORT int32_t film_dng_sdk_open(const char *path, uint64_t heap_budget,
									  const uint8_t *cancel, uint32_t threads,
									  uint32_t apply_profile_corrections, FilmDngInfo *out,
									  FilmDngHandle **handle_out) {
	if (!path || !out || !handle_out) return kInternal;
	*handle_out = nullptr;
	try {
		std::unique_ptr<FilmDngHandle> handle(
			new FilmDngHandle(".", heap_budget, 0, threads, apply_profile_corrections != 0));
		const int32_t rc = ParseIntoHandle(*handle, path, cancel, out);
		if (rc != kOk) return rc;
		*handle_out = handle.release();
		return kOk;
	} catch (const std::bad_alloc &) {
		SetMessage(out, "bad_alloc");
		return kMemoryBudget;
	} catch (...) {
		SetMessage(out, "unknown exception");
		return kInternal;
	}
}

// Metadata parsing is complete and no area task is running. Use the exact
// worker count selected by pixel-buffer and Lensfun scratch admission.
FILM_EXPORT void film_dng_sdk_set_render_threads(FilmDngHandle *handle, uint32_t threads) {
	if (handle && !handle->consumed) handle->host.SetRenderThreads(threads);
}

// Decodes an already-opened handle into an empty, preallocated output fd.
FILM_EXPORT int32_t film_dng_sdk_decode_opened(FilmDngHandle *handle, int out_fd, const char *scratch_dir,
											   uint64_t heap_budget, uint64_t disk_budget,
											   const uint8_t *cancel,
											   const FilmLensfunHooks *lensfun,
											   FilmDngInfo *out) {
	if (!handle || out_fd < 0 || !scratch_dir || !out) return kInternal;
	return DecodeOpenedHandle(*handle, out_fd, scratch_dir, heap_budget, disk_budget, cancel, lensfun, out);
}

FILM_EXPORT void film_dng_sdk_timing(const FilmDngHandle *handle, FilmDngTiming *out) {
	if (handle && out) *out = handle->timing;
}

FILM_EXPORT void film_dng_sdk_close(FilmDngHandle *handle) {
	delete handle;
}

// Full decode into an already created, empty output file descriptor.
FILM_EXPORT int32_t film_dng_sdk_decode(const char *path, int out_fd, const char *scratch_dir,
										uint64_t heap_budget, uint64_t disk_budget,
										const uint8_t *cancel, uint32_t threads,
										uint32_t apply_profile_corrections,
										const FilmLensfunHooks *lensfun,
										FilmDngInfo *out) {
	if (!path || out_fd < 0 || !scratch_dir || !out) return kInternal;
	try {
		FilmDngHandle handle(scratch_dir, heap_budget, disk_budget, threads, apply_profile_corrections != 0);
		const int32_t rc = ParseIntoHandle(handle, path, cancel, out);
		if (rc != kOk) return rc;
		return DecodeOpenedHandle(handle, out_fd, scratch_dir, heap_budget, disk_budget, cancel, lensfun, out);
	} catch (const std::bad_alloc &) {
		SetMessage(out, "bad_alloc");
		return kMemoryBudget;
	} catch (...) {
		SetMessage(out, "unknown exception");
		return kInternal;
	}
}
