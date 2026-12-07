// SPDX-License-Identifier: GPL-3.0-only
#include <HalideRuntimeWebGPU.h>
#define WEAK
#include "device_interface.h"
#undef WEAK

#include <algorithm>
#include <array>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

extern "C" {
void halide_use_jit_module();
void halide_release_jit_module();
int halide_device_and_host_malloc(void *, halide_buffer_t *, const halide_device_interface_t *);
int halide_device_and_host_free(void *, halide_buffer_t *);

void *filmroom_fotu_gpu_allocate(uint64_t bytes);
void filmroom_fotu_gpu_free(void *buffer);
bool filmroom_fotu_gpu_write(const void *buffer, const uint8_t *data, size_t bytes);
bool filmroom_fotu_gpu_read(const void *buffer, uint8_t *data, size_t bytes);
void *filmroom_fotu_gpu_compile(const char *code, size_t bytes, const char *entry,
                               const uint32_t threads[3], uint32_t shared, bool uniforms);
void filmroom_fotu_gpu_release_pipeline(void *pipeline);
bool filmroom_fotu_gpu_dispatch(const void *pipeline, const void *const *buffers, size_t buffer_count,
                                const uint32_t *uniforms, size_t word_count, const uint32_t groups[3]);
}

namespace {

void *handle(const halide_buffer_t *buffer) {
    return reinterpret_cast<void *>(buffer->device);
}

int allocate(void *, halide_buffer_t *buffer) {
    if (buffer->device) return 0;
    void *device = filmroom_fotu_gpu_allocate(buffer->size_in_bytes());
    if (!device) return halide_error_code_device_malloc_failed;
    buffer->device = reinterpret_cast<uint64_t>(device);
    buffer->device_interface = halide_webgpu_device_interface();
    halide_use_jit_module();
    return 0;
}

int free_buffer(void *, halide_buffer_t *buffer) {
    filmroom_fotu_gpu_free(handle(buffer));
    buffer->device = 0;
    buffer->device_interface = nullptr;
    halide_release_jit_module();
    return 0;
}

int upload(void *, halide_buffer_t *buffer) {
    return filmroom_fotu_gpu_write(handle(buffer), buffer->begin(), buffer->size_in_bytes())
        ? 0 : halide_error_code_copy_to_device_failed;
}

int download(void *, halide_buffer_t *buffer) {
    return filmroom_fotu_gpu_read(handle(buffer), buffer->begin(), buffer->size_in_bytes())
        ? 0 : halide_error_code_copy_to_host_failed;
}

int allocate_host(void *context, halide_buffer_t *buffer) {
    return halide_default_device_and_host_malloc(context, buffer, halide_webgpu_device_interface());
}

int free_host(void *context, halide_buffer_t *buffer) {
    return halide_default_device_and_host_free(context, buffer, halide_webgpu_device_interface());
}

// All dispatches complete before returning, and the resident device belongs to Filmroom.
int sync(void *, halide_buffer_t *) { return 0; }
int release(void *) { return 0; }

const halide_device_interface_impl_t implementation = {
    halide_use_jit_module, halide_release_jit_module, allocate, free_buffer, sync, release,
    download, upload, allocate_host, free_host, halide_default_buffer_copy,
    halide_default_device_crop, halide_default_device_slice, halide_default_device_release_crop,
    halide_default_device_wrap_native, halide_default_device_detach_native,
};

const halide_device_interface_t interface = {
    halide_device_malloc, halide_device_free, halide_device_sync, halide_device_release,
    halide_copy_to_host, halide_copy_to_device, halide_device_and_host_malloc, halide_device_and_host_free,
    halide_buffer_copy, halide_device_crop, halide_device_slice, halide_device_release_crop,
    halide_device_wrap_native, halide_device_detach_native, nullptr, &implementation,
};

using Pipeline = std::unique_ptr<void, decltype(&filmroom_fotu_gpu_release_pipeline)>;
struct Kernel {
    std::string_view name;
    std::string_view source;
    std::array<uint32_t, 4> workgroup = {};
    Pipeline pipeline{nullptr, filmroom_fotu_gpu_release_pipeline};
};

struct Module {
    std::string_view common;
    std::vector<Kernel> kernels;
};

std::mutex module_lock;

uint32_t uniform_value(halide_type_t type, const void *value) {
    uint32_t bits = 0;
    std::memcpy(&bits, value, type.bytes());
    if (type.code == halide_type_int) {
        if (type.bits == 8) return uint32_t(int32_t(int8_t(bits)));
        if (type.bits == 16) return uint32_t(int32_t(int16_t(bits)));
    }
    return bits;
}

int shader_error(void *context, const char *operation, const char *name, int code) {
    char message[384];
    std::snprintf(message, sizeof(message), "Fotufilm wgpu %s kernel=%s\n", operation, name);
    halide_error(context, message);
    return code;
}

} // namespace

extern "C" const halide_device_interface_t *halide_webgpu_device_interface() {
    return &interface;
}

extern "C" int halide_webgpu_initialize_kernels(void *, void **state, const char *source, int size) {
    const std::lock_guard guard(module_lock);
    if (*state) return 0;
    if (size < 2 || source[size - 1] != '\0') return halide_error_code_bad_type;
    std::string_view program(source, size - 1);
    constexpr std::string_view marker = "// halide-kernel ";
    size_t start = program.find(marker);
    if (start == std::string_view::npos) return halide_error_code_bad_type;
    auto module = std::make_unique<Module>();
    module->common = program.substr(0, start);
    while (start != std::string_view::npos) {
        const size_t body = program.find('\n', start + marker.size());
        if (body == std::string_view::npos) return halide_error_code_bad_type;
        const size_t end = program.find(marker, body);
        module->kernels.push_back({program.substr(start + marker.size(), body - start - marker.size()),
                                   program.substr(body, end == std::string_view::npos ? end : end - body)});
        start = end;
    }
    // The two AOT modules and the resident GPU share the process lifetime.
    *state = module.release();
    return 0;
}

// The AOT wrappers retain one state pointer per module across calls.
extern "C" void halide_webgpu_finalize_kernels(void *, void *) {}

extern "C" int halide_webgpu_run(void *context, void *state, const char *name,
                                int groups_x, int groups_y, int groups_z,
                                int threads_x, int threads_y, int threads_z, int shared,
                                halide_type_t types[], void *args[], int8_t is_buffer[]) {
    const std::lock_guard guard(module_lock);
    auto &module = *static_cast<Module *>(state);
    auto kernel = std::find_if(module.kernels.begin(), module.kernels.end(),
                               [&](const Kernel &candidate) { return candidate.name == name; });
    if (kernel == module.kernels.end()) {
        return shader_error(context, "missing kernel", name, halide_error_code_generic_error);
    }
    std::vector<const void *> buffers;
    std::vector<uint32_t> uniforms;
    for (size_t i = 0; args[i]; ++i) {
        if (is_buffer[i]) {
            const auto *buffer = static_cast<const halide_buffer_t *>(args[i]);
            if (!buffer->device) return halide_error_code_no_device_interface;
            buffers.push_back(handle(buffer));
        } else {
            if (types[i].bytes() > sizeof(uint32_t)) return halide_error_code_bad_type;
            uniforms.push_back(uniform_value(types[i], args[i]));
        }
    }
    const std::array<uint32_t, 4> dimensions{
        uint32_t(threads_x), uint32_t(threads_y), uint32_t(threads_z), uint32_t(shared)};
    if (!kernel->pipeline || kernel->workgroup != dimensions) {
        std::string source(module.common);
        source.append(kernel->source);
        kernel->pipeline.reset(filmroom_fotu_gpu_compile(
            source.data(), source.size(), name, dimensions.data(), dimensions[3], !uniforms.empty()));
        if (!kernel->pipeline) {
            return shader_error(context, "create pipeline", name, halide_error_code_generic_error);
        }
        kernel->workgroup = dimensions;
    }
    const uint32_t groups[3] = {uint32_t(groups_x), uint32_t(groups_y), uint32_t(groups_z)};
    return filmroom_fotu_gpu_dispatch(kernel->pipeline.get(), buffers.data(), buffers.size(),
                                      uniforms.data(), uniforms.size(), groups)
        ? 0 : shader_error(context, "dispatch", name, halide_error_code_device_run_failed);
}
