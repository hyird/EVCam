#pragma once

#include "gl.h"

#include <array>
#include <cstdint>
#include <vector>

namespace evcam {

struct WatermarkAtlas {
    static constexpr int kGlyphCount = geometry::kWatermarkGlyphCount;
    static constexpr int kHeaderCount = 5;
    static constexpr int kMetricCount = kHeaderCount + kGlyphCount * 3;

    int width = 0;
    int height = 0;
    std::vector<uint8_t> rgba;
    std::array<float, kMetricCount> metrics{};
};

class Watermark {
public:
    static constexpr int kGlyphCount = WatermarkAtlas::kGlyphCount;
    static constexpr int kMaxVisibleChars = geometry::kWatermarkVisibleChars;
    static constexpr int kMaxVertices = geometry::kWatermarkMaxVertices;

    bool initialize(const WatermarkAtlas& atlas, int clientVersion, int canvasWidth, int canvasHeight);
    bool drawTime();
    void release();

private:
    void rebuildVertices(int64_t epochSeconds);

    int clientVersion_ = 2;
    GLuint texture_ = 0, program_ = 0, vbo_ = 0, vao_ = 0;
    geometry::WatermarkLayout layout_{};
    std::array<InterleavedVertex, kMaxVertices> vertices_{};
    GLsizei vertexCount_ = 0;
    int64_t second_ = -1;
};

}  // namespace evcam
