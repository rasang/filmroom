// SPDX-License-Identifier: GPL-3.0-only
#include "filmroom_fotu.h"

#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <ios>
#include <mutex>
#include <stdexcept>

namespace {

using namespace filmroom::fotu;

struct Work {
    std::atomic<bool> cancel{false};
    std::atomic<int> rows{0};
    uint64_t vulkan_detail = 0;
};

std::mutex render_lock;

class BitmapPixels {
public:
    BitmapPixels(JNIEnv *env, jobject bitmap, int width, int height)
        : env_(env), bitmap_(bitmap) {
        if (!bitmap || AndroidBitmap_getInfo(env, bitmap, &info_) != ANDROID_BITMAP_RESULT_SUCCESS
            || info_.width != unsigned(width) || info_.height != unsigned(height)
            || info_.format != ANDROID_BITMAP_FORMAT_RGBA_8888
            || AndroidBitmap_lockPixels(env, bitmap, &pixels_) != ANDROID_BITMAP_RESULT_SUCCESS) {
            throw std::invalid_argument("Invalid Fotufilm bitmap");
        }
    }

    ~BitmapPixels() { AndroidBitmap_unlockPixels(env_, bitmap_); }
    uint8_t *row(int y) { return static_cast<uint8_t *>(pixels_) + size_t(y) * info_.stride; }

private:
    JNIEnv *env_;
    jobject bitmap_;
    AndroidBitmapInfo info_{};
    void *pixels_ = nullptr;
};

class MappedRgb {
public:
    MappedRgb(const std::string &path, size_t bytes, bool output) : bytes_(bytes) {
        int fd = open(path.c_str(), (output ? O_CREAT | O_EXCL | O_RDWR : O_RDONLY) | O_CLOEXEC, 0600);
        if (fd == -1) throw std::ios_base::failure("Open Fotufilm spool");
        struct stat info {};
        bool ready = output ? posix_fallocate(fd, 0, off_t(bytes)) == 0
            : fstat(fd, &info) == 0 && S_ISREG(info.st_mode) && info.st_size == off_t(bytes);
        if (ready) {
            addr_ = mmap(nullptr, bytes, output ? PROT_READ | PROT_WRITE : PROT_READ,
                         output ? MAP_SHARED : MAP_PRIVATE, fd, 0);
        }
        close(fd);
        if (addr_ == MAP_FAILED) throw std::ios_base::failure("Map Fotufilm spool");
    }

    ~MappedRgb() { munmap(addr_, bytes_); }
    float *data() const { return static_cast<float *>(addr_); }
    bool flush() const { return msync(addr_, bytes_, MS_SYNC) == 0; }

private:
    size_t bytes_;
    void *addr_ = MAP_FAILED;
};

size_t checked_pixels(int width, int height, float strength) {
    const auto count = int64_t(width) * height;
    if (width <= 0 || width > 30000 || height <= 0 || height > 30000
        || count > 150000000 || !std::isfinite(strength) || strength < 0 || strength > 1) {
        throw std::invalid_argument("Invalid Fotufilm dimensions");
    }
    return size_t(count);
}

std::string read_string(JNIEnv *env, jstring text) {
    if (!text) throw std::invalid_argument("Fotufilm argument missing");
    const char *value = env->GetStringUTFChars(text, nullptr);
    if (!value) throw std::bad_alloc();
    try {
        std::string result(value);
        env->ReleaseStringUTFChars(text, value);
        return result;
    } catch (...) {
        env->ReleaseStringUTFChars(text, value);
        throw;
    }
}

std::vector<std::string> read_options(JNIEnv *env, jobjectArray values) {
    const jsize count = env->GetArrayLength(values);
    if (count < 7 || count > 256) throw std::invalid_argument("Invalid Fotufilm argument count");
    std::vector<std::string> options;
    options.reserve(count);
    for (jsize i = 0; i < count; ++i) {
        const auto value = static_cast<jstring>(env->GetObjectArrayElement(values, i));
        options.push_back(read_string(env, value));
        env->DeleteLocalRef(value);
    }
    return options;
}

float decode(uint8_t value) {
    const float v = value / 255.0f;
    return v <= 0.04045f ? v / 12.92f : std::pow((v + 0.055f) / 1.055f, 2.4f);
}

uint8_t encode(float v) {
    const float x = std::clamp(v, 0.0f, 1.0f);
    return uint8_t(std::lround(255.0f * (x <= 0.0031308f ? 12.92f * x
        : 1.055f * std::pow(x, 1.0f / 2.4f) - 0.055f)));
}

bool convert_rgb(const float *input, float *rgba, size_t pixels, const Work &work) {
    for (size_t i = 0; i < pixels; ++i) {
        if ((i & 65535) == 0 && work.cancel.load()) return false;
        const float *pixel = input + i * 3;
        if (!std::isfinite(pixel[0]) || !std::isfinite(pixel[1]) || !std::isfinite(pixel[2])) {
            throw std::invalid_argument("Nonfinite Fotufilm input");
        }
        to_scene(pixel, rgba + i * 4);
    }
    return true;
}

template <class F>
jint guarded(F &&work) {
    try {
        return work();
    } catch (const std::bad_alloc &) {
        return memory;
    } catch (const std::ios_base::failure &) {
        return storage;
    } catch (const std::invalid_argument &) {
        return invalid;
    } catch (...) {
        return failed;
    }
}

Work &request(jlong handle) { return *reinterpret_cast<Work *>(handle); }

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_dev_filmroom_fotufilm_NativeFotu_nativeBackend(JNIEnv *, jobject) {
    return guarded([] { return vulkan_backend(); });
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_filmroom_fotufilm_NativeFotu_nativeCreate(JNIEnv *, jobject) {
    try { return reinterpret_cast<jlong>(new Work); } catch (...) { return 0; }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_filmroom_fotufilm_NativeFotu_nativeDestroy(JNIEnv *, jobject, jlong work) {
    delete reinterpret_cast<Work *>(work);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_filmroom_fotufilm_NativeFotu_nativeCancel(JNIEnv *, jobject, jlong work) {
    request(work).cancel.store(true);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_filmroom_fotufilm_NativeFotu_nativeRows(JNIEnv *, jobject, jlong work) {
    return request(work).rows.load();
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_filmroom_fotufilm_NativeFotu_nativeVulkanDetail(JNIEnv *, jobject, jlong work) {
    return static_cast<jlong>(request(work).vulkan_detail);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_filmroom_fotufilm_NativeFotu_nativeBitmap(
    JNIEnv *env, jobject, jlong handle, jobject bitmap, jobject linear, jobject destination,
    jint width, jint height, jfloat strength, jobjectArray args) {
    return guarded([&]() -> jint {
        auto &work = request(handle);
        const size_t pixels = checked_pixels(width, height, strength);
        std::vector<float> scene(pixels * 4), output(pixels * 3);
        if (linear) {
            auto *rgb = static_cast<const float *>(env->GetDirectBufferAddress(linear));
            if (!rgb || env->GetDirectBufferCapacity(linear) != jlong(pixels * 12)) return invalid;
            if (!convert_rgb(rgb, scene.data(), pixels, work)) return cancelled;
        } else {
            BitmapPixels input(env, bitmap, width, height);
            static const auto inverse_srgb = [] {
                std::array<float, 256> values{};
                for (size_t i = 0; i < values.size(); ++i) values[i] = decode(uint8_t(i));
                return values;
            }();
            for (int y = 0; y < height; ++y) {
                if (work.cancel.load()) return cancelled;
                const auto *row = input.row(y);
                for (int x = 0; x < width; ++x) {
                    const auto *pixel = row + x * 4;
                    const int white = 255 - pixel[3];
                    const float rgb[] = {
                        inverse_srgb[std::min(255, pixel[0] + white)],
                        inverse_srgb[std::min(255, pixel[1] + white)],
                        inverse_srgb[std::min(255, pixel[2] + white)],
                    };
                    to_scene(rgb, scene.data() + (size_t(y) * width + x) * 4);
                }
            }
        }
        const auto options = read_options(env, args);
        std::lock_guard<std::mutex> lock(render_lock);
        if (work.cancel.load()) return cancelled;
        const int status = render({scene.data(), output.data(), width, height, work.cancel, work.rows, strength}, options);
        if (status != ok) {
            if (status < 0) work.vulkan_detail = vulkan_failure_detail();
            return status;
        }
        BitmapPixels result(env, destination, width, height);
        for (int y = 0; y < height; ++y) {
            if (work.cancel.load()) return cancelled;
            auto *row = result.row(y);
            const float *source = output.data() + size_t(y) * width * 3;
            for (int x = 0; x < width; ++x) {
                for (int c = 0; c < 3; ++c) row[x * 4 + c] = encode(source[x * 3 + c]);
                row[x * 4 + 3] = 255;
            }
        }
        __android_log_print(ANDROID_LOG_INFO, "FilmroomFotufilm", "Vulkan preview %dx%d", width, height);
        return ok;
    });
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_filmroom_fotufilm_NativeFotu_nativeSpool(
    JNIEnv *env, jobject, jlong handle, jstring input_path, jstring output_path,
    jint width, jint height, jfloat strength, jobjectArray args) {
    return guarded([&]() -> jint {
        auto &work = request(handle);
        const size_t pixels = checked_pixels(width, height, strength);
        std::vector<float> scene(pixels * 4);
        {
            const MappedRgb input(read_string(env, input_path), pixels * 12, false);
            if (!convert_rgb(input.data(), scene.data(), pixels, work)) return cancelled;
        }
        const auto options = read_options(env, args);
        std::lock_guard<std::mutex> lock(render_lock);
        if (work.cancel.load()) return cancelled;
        const MappedRgb output(read_string(env, output_path), pixels * 12, true);
        const int status = render({scene.data(), output.data(), width, height, work.cancel, work.rows, strength}, options);
        if (status != ok) {
            if (status < 0) work.vulkan_detail = vulkan_failure_detail();
            return status;
        }
        if (!output.flush()) return storage;
        __android_log_print(ANDROID_LOG_INFO, "FilmroomFotufilm", "Vulkan export %dx%d", width, height);
        return ok;
    });
}
