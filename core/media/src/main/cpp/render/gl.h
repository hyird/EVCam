#pragma once

#include "log.h"
#include "renderer_geometry.h"

#include <EGL/egl.h>
#include <GLES2/gl2.h>

namespace evcam {

inline bool eglFailure(const char* operation) {
    setError("%s failed (EGL 0x%x)", operation, eglGetError());
    return false;
}

inline bool glOk(const char* operation) {
    const GLenum error = glGetError();
    if (error == GL_NO_ERROR) return true;
    setError("%s failed (GL 0x%x)", operation, error);
    while (glGetError() != GL_NO_ERROR) {}
    return false;
}

constexpr GLuint kPosition = 0, kUv = 1;

inline void draw(const geometry::Quad& quad) {
    glVertexAttribPointer(kPosition, 2, GL_FLOAT, GL_FALSE, 0, quad.position.data());
    glVertexAttribPointer(kUv, 2, GL_FLOAT, GL_FALSE, 0, quad.uv.data());
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

}  // namespace evcam
