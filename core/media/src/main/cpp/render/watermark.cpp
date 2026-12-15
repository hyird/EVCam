#include "watermark.h"

#include "scene.h"

#include <algorithm>
#include <chrono>
#include <cstddef>
#include <cstring>
#include <ctime>

namespace evcam {

bool Watermark::initialize(const WatermarkAtlas& atlas, int clientVersion, int canvasWidth, int canvasHeight) {
    if (atlas.width <= 0 || atlas.height <= 0 || canvasWidth <= 0 || canvasHeight <= 0 ||
        atlas.rgba.size() != static_cast<std::size_t>(atlas.width) * static_cast<std::size_t>(atlas.height) * 4) {
        setError("Invalid RGBA watermark atlas (%dx%d, %zu bytes)", atlas.width, atlas.height, atlas.rgba.size());
        return false;
    }
    clientVersion_ = clientVersion;
    cellHeight_ = atlas.metrics[0];
    spaceAdvance_ = atlas.metrics[1];
    padX_ = atlas.metrics[2];
    originX_ = atlas.metrics[3];
    originY_ = atlas.metrics[4];
    for (int i = 0; i < kGlyphCount; ++i) {
        const int base = WatermarkAtlas::kHeaderCount + i * 3;
        glyphs_[i] = {atlas.metrics[base], atlas.metrics[base + 1], atlas.metrics[base + 2]};
    }

    width_ = canvasWidth;
    height_ = canvasHeight;
    program_ = textureProgram(clientVersion_);
    texture_ = newTexture(GL_TEXTURE_2D);
    glGenBuffers(1, &vbo_);
    if (!program_ || !texture_ || !vbo_) return false;

    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(vertices_), nullptr, GL_DYNAMIC_DRAW);
    if (clientVersion_ >= 3) {
        glGenVertexArrays(1, &vao_);
        if (!vao_) {
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            return false;
        }
        glBindVertexArray(vao_);
        glEnableVertexAttribArray(kPosition);
        glEnableVertexAttribArray(kUv);
        glVertexAttribPointer(kPosition, 2, GL_FLOAT, GL_FALSE, sizeof(InterleavedVertex),
                              reinterpret_cast<const void*>(0));
        glVertexAttribPointer(kUv, 2, GL_FLOAT, GL_FALSE, sizeof(InterleavedVertex),
                              reinterpret_cast<const void*>(2 * sizeof(float)));
        glBindVertexArray(0);
    }
    glBindBuffer(GL_ARRAY_BUFFER, 0);

    glBindTexture(GL_TEXTURE_2D, texture_);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, atlas.width, atlas.height, 0, GL_RGBA, GL_UNSIGNED_BYTE,
                 atlas.rgba.data());
    glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);  // Android bitmaps are premultiplied.
    return glOk("initialize watermark atlas");
}

void Watermark::rebuildVertices(int64_t epochSeconds) {
    const auto time = static_cast<time_t>(epochSeconds);
    std::tm local{};
    if (!localtime_r(&time, &local)) return;
    const int year = std::clamp(local.tm_year + 1900, 0, 9999);
    const int mon = std::clamp(local.tm_mon + 1, 1, 12);
    const int day = std::clamp(local.tm_mday, 1, 31);
    const int hour = std::clamp(local.tm_hour, 0, 23);
    const int min = std::clamp(local.tm_min, 0, 59);
    const int sec = std::clamp(local.tm_sec, 0, 59);

    // Glyph indices: 0..9 digits, 10 '年', 11 '月', 12 '日', 13 ':' and -1 for space.
    const int sequence[19] = {
        (year / 1000) % 10, (year / 100) % 10, (year / 10) % 10, year % 10, 10,
        (mon / 10) % 10, mon % 10, 11,
        (day / 10) % 10, day % 10, 12,
        -1,
        (hour / 10) % 10, hour % 10, 13,
        (min / 10) % 10, min % 10, 13,
        (sec / 10) % 10,
    };
    const int lastDigit = sec % 10;

    const float dx = 2.f / width_;
    const float dy = 2.f / height_;
    float penX = originX_;
    const float top = 1.f - originY_ * dy;
    const float bottom = top - cellHeight_ * dy;

    std::size_t out = 0;
    const auto emit = [&](int glyphIndex) {
        if (glyphIndex < 0) {
            penX += spaceAdvance_;
            return;
        }
        const auto& g = glyphs_[glyphIndex];
        const float left = (penX - padX_) * dx - 1.f;
        const float right = (penX + g.advance + padX_) * dx - 1.f;
        vertices_[out++] = {left, top, g.u0, 0.f};
        vertices_[out++] = {right, top, g.u1, 0.f};
        vertices_[out++] = {left, bottom, g.u0, 1.f};
        vertices_[out++] = {right, top, g.u1, 0.f};
        vertices_[out++] = {left, bottom, g.u0, 1.f};
        vertices_[out++] = {right, bottom, g.u1, 1.f};
        penX += g.advance;
    };
    for (const int code : sequence) emit(code);
    emit(lastDigit);
    vertexCount_ = static_cast<GLsizei>(out);
    if (!vertexCount_) return;

    const auto bytes = static_cast<GLsizeiptr>(out * sizeof(InterleavedVertex));
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    if (clientVersion_ >= 3) {
        if (auto* mapped = glMapBufferRange(GL_ARRAY_BUFFER, 0, bytes,
                                            GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT)) {
            std::memcpy(mapped, vertices_.data(), static_cast<std::size_t>(bytes));
            glUnmapBuffer(GL_ARRAY_BUFFER);
        } else {
            glBufferSubData(GL_ARRAY_BUFFER, 0, bytes, vertices_.data());
        }
    } else {
        glBufferSubData(GL_ARRAY_BUFFER, 0, bytes, vertices_.data());
    }
    glBindBuffer(GL_ARRAY_BUFFER, 0);
}

bool Watermark::drawTime() {
    using namespace std::chrono;
    const auto nowSec = duration_cast<seconds>(system_clock::now().time_since_epoch()).count();
    if (second_ != nowSec) {
        rebuildVertices(nowSec);
        second_ = nowSec;
    }
    if (!vertexCount_) return true;
    glBindTexture(GL_TEXTURE_2D, texture_);
    glUseProgram(program_);
    glEnable(GL_BLEND);
    if (clientVersion_ >= 3) {
        glBindVertexArray(vao_);
        glDrawArrays(GL_TRIANGLES, 0, vertexCount_);
        glBindVertexArray(0);
    } else {
        glBindBuffer(GL_ARRAY_BUFFER, vbo_);
        glEnableVertexAttribArray(kPosition);
        glEnableVertexAttribArray(kUv);
        glVertexAttribPointer(kPosition, 2, GL_FLOAT, GL_FALSE, sizeof(InterleavedVertex),
                              reinterpret_cast<const void*>(0));
        glVertexAttribPointer(kUv, 2, GL_FLOAT, GL_FALSE, sizeof(InterleavedVertex),
                              reinterpret_cast<const void*>(2 * sizeof(float)));
        glDrawArrays(GL_TRIANGLES, 0, vertexCount_);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }
    glDisable(GL_BLEND);
    return glOk("draw watermark");
}

void Watermark::release() {
    if (vao_) glDeleteVertexArrays(1, &vao_);
    if (vbo_) glDeleteBuffers(1, &vbo_);
    if (texture_) glDeleteTextures(1, &texture_);
    if (program_) glDeleteProgram(program_);
    vao_ = vbo_ = texture_ = program_ = 0;
}

}  // namespace evcam
