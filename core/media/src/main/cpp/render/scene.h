#pragma once

#include "fisheye_lut.h"
#include "gl.h"

namespace evcam {

GLuint newTexture(GLenum target);
GLuint textureProgram(int clientVersion);

struct CameraImage {
    GLuint texture = 0;
    LensUniforms profile;
    int lensSlot = kIdentityLensSlot;
    bool online = false;
};
using CameraImages = std::array<CameraImage, kCameraCount>;

// Uniforms and VAOs are context-local state. Both preview and encoder contexts
// sample zero-copy GL_TEXTURE_EXTERNAL_OES EGLImage targets directly.
class SceneProgram {
public:
    bool initialize(GLenum target, int clientVersion);
    void release();
    void updateLenses(const LensPlan& plan, int slots);
    void render(const CameraImages& images);
    void offlineBlit();
    void previewCamera(GLuint texture, const geometry::Quad& quad, int lensSlot, const LensUniforms& profile);

private:
    void bindGeometry(GLuint vao, GLuint vbo) const;
    void unbindGeometry() const;
    void applyLens(int lensSlot, const LensUniforms& profile);

    GLenum target_ = 0;
    int clientVersion_ = 2;
    bool useLut_ = false;
    bool useUbo_ = false;
    GLuint camera_ = 0, offline_ = 0, lensLut_ = 0;
    GLuint staticVbo_ = 0, dynamicVbo_ = 0, staticVao_ = 0, dynamicVao_ = 0, lensUbo_ = 0;
    GLint lensLayerLoc_ = -1, lensSlotLoc_ = -1, inverseZoom_ = -1, distortion_ = -1, lens_ = -1;
    int activeLensSlot_ = -2;
    LensTable appliedLenses_{};
    std::array<bool, kActiveLensSlots> uploadedLutLayers_{};
};

}  // namespace evcam
