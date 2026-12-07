// SPDX-License-Identifier: GPL-3.0-only
#include "filmroom_fotu.h"
#include "FotufilmHalide.h"
#include <HalideRuntime.h>

#include <algorithm>
#include <cmath>
#include <cstring>

namespace filmroom::fotu {
namespace {

// Linear primaries from Fotufilm v1.16 Stages/Exposure.h.
constexpr float kSrgbToRec2020[9] = {
    0.627403896f, 0.329283038f, 0.043313066f,
    0.069097289f, 0.919540395f, 0.011362316f,
    0.016391439f, 0.088013308f, 0.895595253f,
};
constexpr float kRec2020ToSrgb[9] = {
     1.660491f, -0.587641f, -0.072850f,
    -0.124550f,  1.132900f, -0.008349f,
    -0.018151f, -0.100579f,  1.118730f,
};
constexpr float kP3ToSrgb[9] = {
     1.22494018f,  -0.224940176f, 0.0f,
    -0.042056955f,  1.04205695f,  0.0f,
    -0.019637555f, -0.078636046f, 1.09827360f,
};

thread_local GpuOperation gpu_operation = GpuOperation::unknown;
thread_local GpuOperation failed_operation = GpuOperation::unknown;
thread_local uint32_t kernel_id = 0;

void transform(const float *in, float *out, const float *matrix) {
    for (int c = 0; c < 3; ++c) {
        const float *row = matrix + c * 3;
        out[c] = row[0] * in[0] + row[1] * in[1] + row[2] * in[2];
    }
}

uint64_t spectral_identity(const std::vector<float> &exposure, const std::vector<float> &film,
                           const std::vector<float> &paper) {
    uint64_t hash = 14695981039346656037ull;
    for (const auto *table : {&exposure, &film, &paper}) {
        const auto *bytes = reinterpret_cast<const uint8_t *>(table->data());
        for (size_t i = 0; i < table->size() * sizeof(float); ++i) {
            hash ^= bytes[i];
            hash *= 1099511628211ull;
        }
    }
    return hash;
}

bool retry_with_smaller_band(int status) {
    switch (status) {
        case halide_error_code_device_malloc_failed:
        case halide_error_code_out_of_memory:
        case halide_error_code_copy_to_host_failed:
        case halide_error_code_device_buffer_copy_failed:
            return true;
        default:
            return false;
    }
}

} // namespace

void enter_gpu_operation(GpuOperation operation) {
    gpu_operation = operation;
    failed_operation = GpuOperation::unknown;
    kernel_id = 0;
}

void record_gpu_error(const char *message) {
    if (failed_operation != GpuOperation::unknown) return;
    if (std::strstr(message, "Fotufilm wgpu create pipeline")) {
        failed_operation = GpuOperation::create_compute_pipeline;
    } else if (std::strstr(message, "Fotufilm wgpu dispatch")) {
        failed_operation = GpuOperation::submit_commands;
    } else {
        return;
    }
    constexpr char marker[] = " kernel=";
    if (const char *name = std::strstr(message, marker)) {
        uint32_t hash = 2166136261u;
        for (const char *c = name + sizeof(marker) - 1; *c && *c != '\n'; ++c) {
            hash = (hash ^ uint8_t(*c)) * 16777619u;
        }
        kernel_id = std::max(1u, hash & 0xffffffu);
    }
}

uint64_t gpu_failure_detail() {
    const auto operation = failed_operation == GpuOperation::unknown
        ? gpu_operation : failed_operation;
    // Preserve the diagnostic layout. wgpu does not expose VkResult values.
    return (uint64_t(kernel_id) << 40) | (uint64_t(operation) << 32);
}

void to_scene(const float *rgb, float *rgba) {
    transform(rgb, rgba, kSrgbToRec2020);
    rgba[3] = 1.0f;
}

int gpu_backend() {
    return fotufilm_halide_gpu_device();
}

int develop(const Frame &frame, const float *config, const std::vector<float> &exposure,
            const std::vector<float> &film, const std::vector<float> &paper,
            int mask, uint32_t seed) {
    enter_gpu_operation(GpuOperation::validate_frame);
    if (gpu_backend() != 2) return unavailable;
    constexpr int lut_dimension = 33;
    constexpr size_t lut_count = size_t(lut_dimension) * lut_dimension * lut_dimension * 4;
    if (exposure.size() != lut_count || film.size() != lut_count || paper.size() != lut_count) {
        return invalid;
    }
    const auto cache_id = spectral_identity(exposure, film, paper);
    // Restrict the delivered region. The frame graph infers its
    // halo from the original input and keeps global pixel coordinates for grain.
    int max_rows = std::min(frame.height, std::max(1, 2097152 / frame.width));
    std::vector<float> band(size_t(frame.width) * max_rows * 4);
    constexpr int min_retry_rows = 64;
    for (int y = 0; y < frame.height;) {
        if (frame.cancel.load()) return cancelled;
        const int rows = std::min(max_rows, frame.height - y);
        const int status = fotufilm_halide_cuda_process_linear_float_tile(
            frame.scene, band.data(), frame.width, frame.height,
            0, frame.width, y, rows, 0, 0, config, exposure.data(), film.data(), paper.data(),
            lut_dimension, cache_id, mask, seed);
        if (status != 0) {
            if (rows > min_retry_rows && retry_with_smaller_band(status)) {
                max_rows = std::max(min_retry_rows, rows / 2);
                continue;
            }
            return status;
        }
        if (frame.cancel.load()) return cancelled;
        auto *target = frame.result + size_t(y) * frame.width * 3;
        for (size_t i = 0; i < size_t(rows) * frame.width; ++i) {
            auto *pixel = target + i * 3;
            const float *developed = band.data() + i * 4;
            // Match the Fotufilm host's linear Display P3 output before converting gamut.
            const float p3[] = {std::max(developed[0], 0.0f), std::max(developed[1], 0.0f),
                                std::max(developed[2], 0.0f)};
            transform(p3, pixel, kP3ToSrgb);
            if (frame.strength < 1.0f) {
                float source[3];
                transform(frame.scene + (size_t(y) * frame.width + i) * 4, source, kRec2020ToSrgb);
                for (int channel = 0; channel < 3; ++channel) {
                    pixel[channel] = source[channel] + (pixel[channel] - source[channel]) * frame.strength;
                }
            }
            for (int channel = 0; channel < 3; ++channel) {
                if (!std::isfinite(pixel[channel])) return nonfinite_output;
            }
        }
        y += rows;
        frame.rows.store(y);
    }
    return ok;
}

} // namespace filmroom::fotu
