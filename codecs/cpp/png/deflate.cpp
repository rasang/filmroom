// Keep the platform-specific z_stream layout private to zlib's C headers.
// The stream belongs to one synchronous encode call. No JNI handles or
// borrowed buffer pointers are retained between calls.
#include <new>
#include <zlib.h>

extern "C" z_stream *film_png_open() noexcept {
    auto *z = new (std::nothrow) z_stream{};
    if (z && deflateInit(z, Z_BEST_SPEED) != Z_OK) {
        delete z;
        return nullptr;
    }
    return z;
}

extern "C" int film_png_block(z_stream *z, const unsigned char *input, unsigned int count,
                              unsigned char *output, unsigned int capacity, int last) noexcept {
    z->next_in = const_cast<unsigned char *>(input);
    z->avail_in = count;
    z->next_out = output;
    z->avail_out = capacity;
    const int status = deflate(z, last ? Z_FINISH : Z_NO_FLUSH);
    z->next_in = nullptr;
    z->next_out = nullptr;
    if (z->avail_in || !z->avail_out || status != (last ? Z_STREAM_END : Z_OK)) return -1;
    return static_cast<int>(capacity - z->avail_out);
}

extern "C" void film_png_close(z_stream *z) noexcept {
    deflateEnd(z);
    delete z;
}
