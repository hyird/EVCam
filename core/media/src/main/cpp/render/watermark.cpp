#include "watermark.h"

#include "scene.h"

#include <android/bitmap.h>

#include <chrono>

namespace evcam {

bool Watermark::initialize(JNIEnv* env, jclass type, int width, int height) {
    const auto constructor = env->GetMethodID(type, "<init>", "(II)V");
    if (!constructor) return false;
    draw_ = env->GetMethodID(type, "draw", "(J)Landroid/graphics/Bitmap;");
    if (!draw_) return false;
    source_ = env->NewObject(type, constructor, width, height);
    if (!source_ || env->ExceptionCheck()) return false;
    width_ = width;
    height_ = height;
    program_ = textureProgram();
    texture_ = newTexture(GL_TEXTURE_2D);
    glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA); // Android bitmaps are premultiplied.
    return program_ && texture_ && glOk("initialize watermark");
}

bool Watermark::upload(JNIEnv* env, jlong wallMs) {
    const auto bitmap = env->CallObjectMethod(source_, draw_, wallMs);
    if (env->ExceptionCheck() || !bitmap) return false;
    AndroidBitmapInfo info{};
    void* pixels = nullptr;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.stride < info.width * 4 ||
        AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        env->DeleteLocalRef(bitmap);
        setError("Cannot access RGBA watermark");
        return false;
    }
    if (second_ < 0) {
        quad_ = geometry::watermark(width_ / 40, height_ / 36, info.width, info.height, width_, height_);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, info.width, info.height, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    }
    if (info.stride == info.width * 4) {
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, info.width, info.height, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
    } else {
        // ES2 has no UNPACK_ROW_LENGTH. Skip padding without repacking the bitmap.
        for (uint32_t row = 0; row < info.height; ++row) {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, row, info.width, 1, GL_RGBA, GL_UNSIGNED_BYTE,
                            static_cast<const uint8_t*>(pixels) + static_cast<size_t>(row) * info.stride);
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    env->DeleteLocalRef(bitmap);
    return glOk("upload watermark");
}

bool Watermark::drawTime(JNIEnv* env) {
    using namespace std::chrono;
    const auto now = duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count();
    glBindTexture(GL_TEXTURE_2D, texture_);
    if (second_ != now / 1000) {
        if (!upload(env, now)) return false;
        second_ = now / 1000;
    }
    glUseProgram(program_);
    glEnable(GL_BLEND);
    draw(quad_);
    glDisable(GL_BLEND);
    return glOk("draw watermark");
}

void Watermark::release() {
    if (texture_) glDeleteTextures(1, &texture_);
    if (program_) glDeleteProgram(program_);
}

}  // namespace evcam
