#pragma once

#include "gl.h"

namespace evcam {

GLuint newTexture(GLenum target);
GLuint textureProgram();

struct LensUniforms {
    float inverseZoom = 0;
    GLfloat distortion[4]{};
    GLfloat lens[4]{};

    static LensUniforms from(const Lens& source);
};

struct CameraImage {
    GLuint texture = 0;
    LensUniforms profile;
    bool online = false;
};
using CameraImages = std::array<CameraImage, kCameraCount>;

// Uniforms are program state. Even in a share group, each EGL context gets
// its own programs: OES for live preview, ordinary 2D textures for the codec.
class SceneProgram {
public:
    bool initialize(GLenum target);
    void release();
    void render(const CameraImages& images) const;
    void camera(GLuint texture, const geometry::Quad& quad, const LensUniforms& profile) const;
    void offline(const geometry::Quad& quad) const;

private:
    GLenum target_ = 0;
    GLuint camera_ = 0, offline_ = 0;
    GLint inverseZoom_ = -1, distortion_ = -1, lens_ = -1;
};

}  // namespace evcam
