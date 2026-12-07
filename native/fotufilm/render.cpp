// SPDX-License-Identifier: GPL-3.0-only
#include "filmroom_fotu.h"
#include "FotufilmHalide.h"
#include <HalideRuntime.h>

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <mutex>

extern "C" int halide_vulkan_release_unused_device_allocations(void *);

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

thread_local VulkanOperation vulkan_operation = VulkanOperation::unknown;
thread_local VulkanOperation failed_operation = VulkanOperation::unknown;
thread_local int vk_result = 0;
thread_local uint32_t kernel_id = 0;

void transform(const float *in, float *out, const float *matrix) {
    for (int c = 0; c < 3; ++c) {
        const float *row = matrix + c * 3;
        out[c] = row[0] * in[0] + row[1] * in[1] + row[2] * in[2];
    }
}

class TrimVulkanWorkspace {
public:
    explicit TrimVulkanWorkspace(size_t pixels) : large_(pixels > 2097152) {}
    ~TrimVulkanWorkspace() {
        if (large_) halide_vulkan_release_unused_device_allocations(nullptr);
    }

private:
    bool large_;
};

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
        case halide_error_code_device_run_failed:
        case halide_error_code_copy_to_host_failed:
        case halide_error_code_device_buffer_copy_failed:
            return true;
        default:
            return false;
    }
}

} // namespace

void enter_vulkan_operation(VulkanOperation operation) {
    vulkan_operation = operation;
    failed_operation = VulkanOperation::unknown;
    vk_result = 0;
    kernel_id = 0;
}

void record_vulkan_error(const char *message) {
    // Keep the first specific failure. The runtime also reports outer failures as it unwinds.
    constexpr struct {
        const char *text;
        VulkanOperation operation;
    } operations[] = {
        {"vkCreateShaderModule", VulkanOperation::create_shader},
        {"vkCreateDescriptorSetLayout", VulkanOperation::create_descriptors},
        {"vkAllocateDescriptorSets", VulkanOperation::create_descriptors},
        {"vkCreateDescriptorPool", VulkanOperation::create_descriptors},
        {"vkCreatePipelineLayout", VulkanOperation::create_pipeline_layout},
        {"vkCreateComputePipelines", VulkanOperation::create_compute_pipeline},
        {"vkMapMemory", VulkanOperation::map_memory},
        {"vkBindBufferMemory", VulkanOperation::bind_memory},
        {"Allocation failed for block", VulkanOperation::allocate_memory},
        {"vkBeginCommandBuffer", VulkanOperation::record_commands},
        {"vkEndCommandBuffer", VulkanOperation::record_commands},
        {"vkQueueSubmit", VulkanOperation::submit_commands},
        {"vkQueueWaitIdle", VulkanOperation::wait_for_queue},
    };
    if (failed_operation != VulkanOperation::unknown) return;
    for (const auto &entry : operations) {
        if (!std::strstr(message, entry.text)) continue;
        failed_operation = entry.operation;
        // These are standard VkResult names. No driver text enters the shared report.
        constexpr const char *errors[] = {
            "VK_ERROR_OUT_OF_HOST_MEMORY", "VK_ERROR_OUT_OF_DEVICE_MEMORY",
            "VK_ERROR_INITIALIZATION_FAILED", "VK_ERROR_DEVICE_LOST",
            "VK_ERROR_MEMORY_MAP_FAILED", "VK_ERROR_LAYER_NOT_PRESENT",
            "VK_ERROR_EXTENSION_NOT_PRESENT", "VK_ERROR_FEATURE_NOT_PRESENT",
            "VK_ERROR_INCOMPATIBLE_DRIVER", "VK_ERROR_TOO_MANY_OBJECTS",
            "VK_ERROR_FORMAT_NOT_SUPPORTED", "VK_ERROR_FRAGMENTED_POOL", "VK_ERROR_UNKNOWN",
        };
        for (int i = 0; i < int(sizeof(errors) / sizeof(*errors)); ++i) {
            if (std::strstr(message, errors[i])) {
                vk_result = -1 - i;
                break;
            }
        }
        if (failed_operation == VulkanOperation::create_compute_pipeline) {
            constexpr char marker[] = " kernel=";
            if (const char *name = std::strstr(message, marker)) {
                // Hash the generated entry point for the five-minute diagnostic.
                uint32_t hash = 2166136261u;
                for (const char *c = name + sizeof(marker) - 1; *c && *c != '\n'; ++c) {
                    hash = (hash ^ uint8_t(*c)) * 16777619u;
                }
                kernel_id = std::max(1u, hash & 0xffffffu);
            }
        }
        break;
    }
}

uint64_t vulkan_failure_detail() {
    const auto operation = failed_operation == VulkanOperation::unknown
        ? vulkan_operation : failed_operation;
    // High 24 bits: shader id, next 8 bits: operation, low 32 bits: VkResult.
    return (uint64_t(kernel_id) << 40) | (uint64_t(operation) << 32) | uint32_t(vk_result);
}

void to_scene(const float *rgb, float *rgba) {
    transform(rgb, rgba, kSrgbToRec2020);
    rgba[3] = 1.0f;
}

int vulkan_backend() {
    static std::once_flag configure;
    std::call_once(configure, [] { setenv("HL_VK_ALLOC_CONFIG", "0:1:0:0:256", 0); });
    return fotufilm_halide_gpu_device();
}

int develop(const Frame &frame, const float *config, const std::vector<float> &exposure,
            const std::vector<float> &film, const std::vector<float> &paper,
            int mask, uint32_t seed) {
    enter_vulkan_operation(VulkanOperation::validate_frame);
    if (vulkan_backend() != 2) return unavailable;
    constexpr int lut_dimension = 33;
    constexpr size_t lut_count = size_t(lut_dimension) * lut_dimension * lut_dimension * 4;
    if (exposure.size() != lut_count || film.size() != lut_count || paper.size() != lut_count) {
        return invalid;
    }
    // Keep the calibration buffers and compiled shaders. Full-size exports
    // must not hold their discarded intermediate buffers over the next job.
    TrimVulkanWorkspace workspace(size_t(frame.width) * frame.height);
    const auto cache_id = spectral_identity(exposure, film, paper);
    // Restrict the delivered region. The upstream Vulkan graph infers its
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
                halide_vulkan_release_unused_device_allocations(nullptr);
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
