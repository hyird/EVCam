#pragma once

#include "gl.h"

#include <array>
#include <cstdint>
#include <vector>

namespace evcam {

struct WatermarkAtlas {
    static constexpr int kGlyphCount = 14;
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
    static constexpr int kMaxVisibleChars = 18;
    static constexpr int kMaxVertices = kMaxVisibleChars * 6;

    bool initialize(const WatermarkAtlas& atlas, int clientVersion, int canvasWidth, int canvasHeight);
    bool drawTime();
    void release();

private:
    struct Glyph {
        float u0 = 0, u1 = 0, advance = 0;
    };
    void rebuildVertices(int64_t epochSeconds);

    int clientVersion_ = 2;
    GLuint texture_ = 0, program_ = 0, vbo_ = 0, vao_ = 0;
    int width_ = 0, height_ = 0;
    float cellHeight_ = 0, spaceAdvance_ = 0, padX_ = 0, originX_ = 0, originY_ = 0;
    std::array<Glyph, kGlyphCount> glyphs_{};
    std::array<InterleavedVertex, kMaxVertices> vertices_{};
    GLsizei vertexCount_ = 0;
    int64_t second_ = -1;
};

}  // namespace evcam
