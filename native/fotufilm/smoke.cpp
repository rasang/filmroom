// SPDX-License-Identifier: GPL-3.0-only
#include "filmroom_fotu.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <filesystem>

using namespace filmroom::fotu;

int main(int argc, char **argv) {
    if (argc != 2 && argc != 4) return 2;
    const std::string root = argv[1];
    const int width = argc == 4 ? std::atoi(argv[2]) : 257;
    const int height = argc == 4 ? std::atoi(argv[3]) : 193;
    if (width <= 1 || height <= 1) return 2;
    if (vulkan_backend() != 2) {
        std::fprintf(stderr, "Fotufilm Vulkan unavailable\n");
        return 1;
    }
    std::printf("backend=Vulkan %dx%d\n", width, height);
    std::fflush(stdout);
    const size_t pixels = size_t(width) * height;
    std::vector<float> scene(pixels * 4), baseline(pixels * 3), changed(pixels * 3);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const float rgb[3] = {
                0.07f + 0.8f * x / (width - 1),
                0.10f + 0.5f * y / (height - 1),
                0.08f + 0.8f * (width - 1 - x) / (width - 1),
            };
            to_scene(rgb, &scene[(size_t(y) * width + x) * 4]);
        }
    }
    std::atomic<bool> cancel{false};
    std::atomic<int> rows{0};
    const auto run = [&](const char *stock, const char *medium, const char *paper, float ev, float *result) {
        std::vector<std::string> options = {
            root + "/cfg/" + stock + "/" + medium + "/",
            "--self-tables", root, "--stock", stock, "--paper", paper,
            "--ev", std::to_string(ev),
        };
        if (std::string(medium) == "screen") options.push_back("--screen");
        rows.store(0);
        const auto status = render({scene.data(), result, width, height, cancel, rows}, options);
        std::printf("stock=%s medium=%s exposure=%g status=%d rows=%d\n",
                    stock, medium, ev, status, rows.load());
        std::fflush(stdout);
        return status == ok && rows.load() == height;
    };
    if (!run("portra400", "screen", "paper_ektacolor_edge.bin", 0.0f, baseline.data())) return 1;
    if (!run("portra400", "screen", "paper_ektacolor_edge.bin", 1.0f, changed.data())) return 1;
    double difference = 0.0;
    for (size_t i = 0; i < baseline.size(); ++i) difference += std::abs(baseline[i] - changed[i]);
    if (difference / baseline.size() < 0.002) return 1;
    if (!run("acros100", "screen", "paper_ektacolor_edge.bin", 0.0f, changed.data())) return 1;
    if (!run("provia100f", "screen", "paper_ektacolor_edge.bin", 0.0f, changed.data())) return 1;
    if (!run("portra400", "vision-2383", "paper_vision_2383.bin", 0.0f, changed.data())) return 1;
    cancel.store(true);
    const Frame aborted{scene.data(), changed.data(), width, height, cancel, rows};
    if (render(aborted, {root + "/cfg/portra400/screen/"}) != cancelled) return 1;
    return 0;
}
