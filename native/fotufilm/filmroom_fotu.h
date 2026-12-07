// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <atomic>
#include <cstdint>
#include <string>
#include <vector>

namespace filmroom::fotu {

enum Status {
    ok = 0,
    invalid = 2,
    cancelled = 3,
    memory = 4,
    failed = 5,
    unavailable = 6,
    storage = 7,
    nonfinite_output = 8,
};

// Keep these values aligned with FotuVulkanOperation in EngineFailureInfo.kt.
enum class VulkanOperation : uint32_t {
    unknown, validate_frame, upload_tables, upload_scene, upload_configuration,
    upload_grain, run_graph, readback, create_shader, create_descriptors,
    create_pipeline_layout, create_compute_pipeline, map_memory, bind_memory,
    allocate_memory, record_commands, submit_commands, wait_for_queue,
};

void enter_vulkan_operation(VulkanOperation operation);
void record_vulkan_error(const char *message);
uint64_t vulkan_failure_detail();

struct Frame {
    const float *scene; // interleaved linear Rec.2020 RGBA
    float *result;     // interleaved linear sRGB
    int width;
    int height;
    std::atomic<bool> &cancel;
    std::atomic<int> &rows;
    float strength = 1.0f;
};

void to_scene(const float *rgb, float *rgba);
int vulkan_backend();
int develop(const Frame &frame, const float *config, const std::vector<float> &exposure,
            const std::vector<float> &film, const std::vector<float> &paper,
            int mask, uint32_t seed);

// The licensed C++ port resolves the spectral tables and per-frame parameters.
int render(const Frame &frame, const std::vector<std::string> &options);

} // namespace filmroom::fotu
