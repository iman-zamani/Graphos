// JPEG encoding for the screen preview.
// STB_IMAGE_WRITE_STATIC keeps these symbols private: SFML embeds its own copy of stb.
#define STB_IMAGE_WRITE_STATIC
#define STB_IMAGE_WRITE_IMPLEMENTATION
#define STBI_WRITE_NO_STDIO
#include "stb_image_write.h"

#include "jpeg.h"

std::vector<uint8_t> encodeJpeg(const platform::Frame& frame, int quality) {
    std::vector<uint8_t> out;
    out.reserve(static_cast<size_t>(frame.width) * frame.height / 4);
    stbi_write_jpg_to_func(
        [](void* ctx, void* data, int size) {
            auto* v = static_cast<std::vector<uint8_t>*>(ctx);
            auto* p = static_cast<uint8_t*>(data);
            v->insert(v->end(), p, p + size);
        },
        &out, frame.width, frame.height, 3, frame.rgb.data(), quality);
    return out;
}

void downscaleToRgb(const uint8_t* src, int sw, int sh, int stride, bool bgra, int dw, int dh,
                    std::vector<uint8_t>& out) {
    out.resize(static_cast<size_t>(dw) * dh * 3);
    const int ri = bgra ? 2 : 0, bi = bgra ? 0 : 2;
    for (int y = 0; y < dh; ++y) {
        int y0 = y * sh / dh, y1 = std::max(y0 + 1, (y + 1) * sh / dh);
        for (int x = 0; x < dw; ++x) {
            int x0 = x * sw / dw, x1 = std::max(x0 + 1, (x + 1) * sw / dw);
            unsigned r = 0, g = 0, b = 0, n = 0;
            for (int yy = y0; yy < y1; ++yy) {
                const uint8_t* p = src + static_cast<size_t>(yy) * stride + x0 * 4;
                for (int xx = x0; xx < x1; ++xx, p += 4) {
                    r += p[ri]; g += p[1]; b += p[bi]; ++n;
                }
            }
            uint8_t* o = out.data() + (static_cast<size_t>(y) * dw + x) * 3;
            o[0] = static_cast<uint8_t>(r / n);
            o[1] = static_cast<uint8_t>(g / n);
            o[2] = static_cast<uint8_t>(b / n);
        }
    }
}
