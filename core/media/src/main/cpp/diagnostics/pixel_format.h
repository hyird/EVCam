#pragma once

#include <cstdint>

namespace evcam {

// An Android format ID does not identify the vendor's compression or memory layout.
constexpr const char* pixelFormatName(int64_t format) {
    switch (format) {
        case 1: return "RGBA_8888";
        case 2: return "RGBX_8888";
        case 3: return "RGB_888";
        case 4: return "RGB_565";
        case 0x11: return "NV21";
        case 0x22: return "IMPLEMENTATION_DEFINED";
        case 0x23: return "YCbCr_420_888";
        case 0x32315659: return "YV12";
        default: return format < 0 ? "UNKNOWN" : "VENDOR_OR_OTHER";
    }
}

}  // namespace evcam
