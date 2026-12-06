#pragma once
#include "platform.h"
#include <algorithm>
#include <cstdint>
#include <vector>

std::vector<uint8_t> encodeJpeg(const platform::Frame& frame, int quality);

// Box-filter downscale of 32-bit pixels (BGRA/BGRX if bgra, else RGBA) into packed RGB.
void downscaleToRgb(const uint8_t* src, int sw, int sh, int stride, bool bgra, int dw, int dh,
                    std::vector<uint8_t>& out);
