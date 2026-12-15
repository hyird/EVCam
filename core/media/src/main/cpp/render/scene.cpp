#include "scene.h"

#include <GLES2/gl2ext.h>

#include <cstring>

namespace evcam {
namespace {

constexpr GLuint kLensBindingPoint = 0;

constexpr char kVertexEs2[] = R"(
attribute vec2 position;
attribute vec2 uv;
varying mediump vec2 imageUV;
void main() {
    gl_Position = vec4(position, 0.0, 1.0);
    imageUV = uv;
})";

constexpr char kVertexEs3[] = R"(#version 300 es
layout(location = 0) in vec2 position;
layout(location = 1) in vec2 uv;
out mediump vec2 imageUV;
void main() {
    gl_Position = vec4(position, 0.0, 1.0);
    imageUV = uv;
})";

constexpr char kCameraEs2[] = R"(
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying mediump vec2 imageUV;
uniform float inverseZoom;
uniform vec4 distortion;
uniform vec4 lens;
void main() {
    vec2 p = imageUV;
    if (inverseZoom > 0.0) {
        vec2 delta = (p - lens.xy) * inverseZoom;
        vec2 coord = delta * lens.zw;
        float r2 = dot(coord, coord);
        float scale = 1.0 + r2 * (distortion.x + r2 * (distortion.y +
                      r2 * (distortion.z + r2 * distortion.w)));
        p = lens.xy + delta * scale;
        if (p.x < 0.0 || p.x > 1.0 || p.y < 0.0 || p.y > 1.0) {
            gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
            return;
        }
    }
    gl_FragColor = texture2D(image, p);
})";

// Precomputed 128x128 RG16F displacement LUT path: cuts TBDR parameter-buffer
// varyings from 13 to 5 floats and replaces per-pixel 8th-order polynomial ALU
// with a single L1/L2-resident GL_LINEAR texture2DArray lookup.
// Half-texel center mapping: uv * (127.0 / 128.0) + (0.5 / 128.0).
constexpr char kVertexCameraLutEs3[] = R"(#version 300 es
layout(location = 0) in vec2 position;
layout(location = 1) in vec2 uv;
uniform int lensLayer;
out highp vec2 imageUV;
out highp vec2 lutUV;
flat out int vLayer;
void main() {
    gl_Position = vec4(position, 0.0, 1.0);
    imageUV = uv;
    lutUV = uv * 0.9921875 + 0.00390625;
    vLayer = lensLayer;
})";

constexpr char kCameraLutEs3[] = R"(
precision highp float;
uniform highp sampler2DArray lensLut;
in highp vec2 imageUV;
in highp vec2 lutUV;
flat in int vLayer;
out vec4 fragColor;
void main() {
    vec2 p = imageUV;
    float mask = 1.0;
    if (vLayer >= 0) {
        p += texture(lensLut, vec3(lutUV, float(vLayer))).rg;
        mask = (p.x >= 0.0 && p.x <= 1.0 && p.y >= 0.0 && p.y <= 1.0) ? 1.0 : 0.0;
    }
    fragColor = vec4(texture(image, p).rgb * mask, 1.0);
})";

// Fallback std140 UBO polynomial shader if RG16F 2D array allocation is rejected.
constexpr char kVertexCameraEs3[] = R"(#version 300 es
layout(location = 0) in vec2 position;
layout(location = 1) in vec2 uv;
layout(std140) uniform LensBlock {
    vec4 entries[27];
};
uniform int lensSlot;
out highp vec2 imageUV;
out highp vec2 vDelta;
out highp vec2 vCoord;
flat out highp vec4 vDistortion;
flat out highp vec2 vCenter;
flat out int vActive;
void main() {
    gl_Position = vec4(position, 0.0, 1.0);
    imageUV = uv;
    int base = lensSlot * 3;
    float inverseZoom = entries[base + 2].x;
    vActive = inverseZoom > 0.0 ? 1 : 0;
    vec4 lens = entries[base + 1];
    vDistortion = entries[base];
    vCenter = lens.xy;
    vDelta = (uv - lens.xy) * inverseZoom;
    vCoord = vDelta * lens.zw;
})";

constexpr char kCameraEs3[] = R"(
precision highp float;
in highp vec2 imageUV;
in highp vec2 vDelta;
in highp vec2 vCoord;
flat in highp vec4 vDistortion;
flat in highp vec2 vCenter;
flat in int vActive;
out vec4 fragColor;
void main() {
    vec2 p = imageUV;
    float mask = 1.0;
    if (vActive != 0) {
        float r2 = dot(vCoord, vCoord);
        float scale = 1.0 + r2 * (vDistortion.x + r2 * (vDistortion.y +
                      r2 * (vDistortion.z + r2 * vDistortion.w)));
        p = vCenter + vDelta * scale;
        mask = (p.x >= 0.0 && p.x <= 1.0 && p.y >= 0.0 && p.y <= 1.0) ? 1.0 : 0.0;
    }
    fragColor = vec4(texture(image, p).rgb * mask, 1.0);
})";

constexpr char kOfflineEs2[] = R"(
precision mediump float;
varying mediump vec2 imageUV;
void main() {
    vec2 p = (imageUV - 0.5) * vec2(1.45, 1.0);
    vec2 d = abs(p + vec2(0.025, 0.0));
    bool body = d.x < 0.092 && d.y < 0.069;
    bool lens = p.x > 0.079 && p.x < 0.138 && abs(p.y) < (p.x - 0.072);
    bool slash = abs(p.x - p.y) < 0.014 && abs(p.x + p.y) < 0.23;
    vec3 color = body || lens ? vec3(0.44, 0.49, 0.56) : vec3(0.075, 0.09, 0.12);
    gl_FragColor = vec4(slash ? vec3(1.0, 0.4, 0.31) : color, 1.0);
})";

constexpr char kOfflineEs3[] = R"(#version 300 es
precision mediump float;
in mediump vec2 imageUV;
out vec4 fragColor;
void main() {
    vec2 p = (imageUV - 0.5) * vec2(1.45, 1.0);
    vec2 d = abs(p + vec2(0.025, 0.0));
    bool body = d.x < 0.092 && d.y < 0.069;
    bool lens = p.x > 0.079 && p.x < 0.138 && abs(p.y) < (p.x - 0.072);
    bool slash = abs(p.x - p.y) < 0.014 && abs(p.x + p.y) < 0.23;
    vec3 color = body || lens ? vec3(0.44, 0.49, 0.56) : vec3(0.075, 0.09, 0.12);
    fragColor = vec4(slash ? vec3(1.0, 0.4, 0.31) : color, 1.0);
})";

constexpr char kTextureEs2[] = R"(
precision mediump float;
varying mediump vec2 imageUV;
uniform sampler2D image;
void main() {
    gl_FragColor = texture2D(image, imageUV);
})";

constexpr char kTextureEs3[] = R"(#version 300 es
precision mediump float;
in mediump vec2 imageUV;
uniform sampler2D image;
out vec4 fragColor;
void main() {
    fragColor = texture(image, imageUV);
})";

bool supportsExtension(const char* name) {
    return hasExtension(reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS)), name);
}

void setupInterleavedAttribs() {
    constexpr GLsizei stride = sizeof(InterleavedVertex);
    glEnableVertexAttribArray(kPosition);
    glEnableVertexAttribArray(kUv);
    glVertexAttribPointer(kPosition, 2, GL_FLOAT, GL_FALSE, stride, reinterpret_cast<const void*>(0));
    glVertexAttribPointer(kUv, 2, GL_FLOAT, GL_FALSE, stride, reinterpret_cast<const void*>(2 * sizeof(float)));
}

GLuint compile(GLenum type, const char* source, const char* prefix = "") {
    const GLuint shader = glCreateShader(type);
    if (!shader) {
        setError("Cannot allocate GLES shader");
        return 0;
    }
    const char* parts[]{prefix, source};
    glShaderSource(shader, 2, parts, nullptr);
    glCompileShader(shader);
    GLint ok;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (ok) return shader;
    char log[1024]{};
    glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
    setError("GLES shader compile failed: %s", log);
    glDeleteShader(shader);
    return 0;
}

GLuint link(GLuint vertex, const char* source, const char* prefix = "") {
    const GLuint fragment = compile(GL_FRAGMENT_SHADER, source, prefix);
    if (!fragment) return 0;
    const GLuint program = glCreateProgram();
    if (!program) {
        glDeleteShader(fragment);
        setError("Cannot allocate GLES program");
        return 0;
    }
    glAttachShader(program, vertex);
    glAttachShader(program, fragment);
    glDeleteShader(fragment);
    glBindAttribLocation(program, kPosition, "position");
    glBindAttribLocation(program, kUv, "uv");
    glLinkProgram(program);
    GLint ok;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[1024]{};
        glGetProgramInfoLog(program, sizeof(log), nullptr, log);
        setError("GLES program link failed: %s", log);
        glDeleteProgram(program);
        return 0;
    }
    glUseProgram(program);
    glUniform1i(glGetUniformLocation(program, "image"), 0);
    return program;
}

}  // namespace

GLuint newTexture(GLenum target) {
    GLuint texture = 0;
    glGenTextures(1, &texture);
    if (!texture) {
        setError("Cannot allocate GLES texture");
        return 0;
    }
    glBindTexture(target, texture);
    glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    if (glOk("create texture")) return texture;
    glDeleteTextures(1, &texture);
    return 0;
}

GLuint textureProgram(int clientVersion) {
    const bool es3 = clientVersion >= 3;
    const GLuint vertex = compile(GL_VERTEX_SHADER, es3 ? kVertexEs3 : kVertexEs2);
    if (!vertex) return 0;
    const GLuint program = link(vertex, es3 ? kTextureEs3 : kTextureEs2);
    glDeleteShader(vertex);
    return program;
}

bool SceneProgram::initialize(GLenum target, int clientVersion) {
    target_ = target;
    clientVersion_ = clientVersion;
    appliedLenses_ = {};
    uploadedLutLayers_ = {};
    activeLensSlot_ = -2;
    const bool es3Ready = clientVersion >= 3 &&
                          (target == GL_TEXTURE_2D || supportsExtension("GL_OES_EGL_image_external_essl3"));
    const auto plainVertex = compile(GL_VERTEX_SHADER, es3Ready ? kVertexEs3 : kVertexEs2);
    if (!plainVertex) return false;

    // Some GLES translators identify external samplers before preprocessing.
    // The encoder shader must not contain an OES declaration, even in a disabled branch.
    const char* es3Prefix = target == GL_TEXTURE_EXTERNAL_OES
        ? "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\nuniform lowp samplerExternalOES image;\n"
        : "#version 300 es\nuniform lowp sampler2D image;\n";
    const char* es2Prefix = target == GL_TEXTURE_EXTERNAL_OES
        ? "#extension GL_OES_EGL_image_external : require\nuniform lowp samplerExternalOES image;\n"
        : "uniform lowp sampler2D image;\n";

    useLut_ = false;
    useUbo_ = false;
    if (es3Ready) {
        while (glGetError() != GL_NO_ERROR) {}
        glActiveTexture(GL_TEXTURE1);
        glGenTextures(1, &lensLut_);
        if (lensLut_) {
            glBindTexture(GL_TEXTURE_2D_ARRAY, lensLut_);
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexStorage3D(GL_TEXTURE_2D_ARRAY, 1, GL_RG16F,
                           kFisheyeLutSize, kFisheyeLutSize, kActiveLensSlots);
            if (glGetError() == GL_NO_ERROR) {
                const GLuint lutVertex = compile(GL_VERTEX_SHADER, kVertexCameraLutEs3);
                if (lutVertex) {
                    camera_ = link(lutVertex, kCameraLutEs3, es3Prefix);
                    glDeleteShader(lutVertex);
                }
                if (camera_) {
                    lensLayerLoc_ = glGetUniformLocation(camera_, "lensLayer");
                    const GLint lutSamplerLoc = glGetUniformLocation(camera_, "lensLut");
                    if (lensLayerLoc_ >= 0 && lutSamplerLoc >= 0) {
                        glUseProgram(camera_);
                        glUniform1i(lutSamplerLoc, 1);
                        useLut_ = true;
                    } else {
                        glDeleteProgram(camera_);
                        camera_ = 0;
                    }
                }
            }
            if (!useLut_) {
                glBindTexture(GL_TEXTURE_2D_ARRAY, 0);
                glDeleteTextures(1, &lensLut_);
                lensLut_ = 0;
                while (glGetError() != GL_NO_ERROR) {}
            }
        }
        glActiveTexture(GL_TEXTURE0);
    }

    if (!useLut_) {
        useUbo_ = es3Ready;
        const auto cameraVertex = useUbo_ ? compile(GL_VERTEX_SHADER, kVertexCameraEs3) : plainVertex;
        if (!cameraVertex) {
            glDeleteShader(plainVertex);
            return false;
        }
        camera_ = link(cameraVertex, useUbo_ ? kCameraEs3 : kCameraEs2,
                       useUbo_ ? es3Prefix : es2Prefix);
        if (cameraVertex != plainVertex) glDeleteShader(cameraVertex);
    }
    if (camera_) offline_ = link(plainVertex, es3Ready ? kOfflineEs3 : kOfflineEs2);
    glDeleteShader(plainVertex);
    if (!offline_) return false;

    if (useLut_) {
        updateLenses({});
    } else if (useUbo_) {
        const GLuint block = glGetUniformBlockIndex(camera_, "LensBlock");
        lensSlotLoc_ = glGetUniformLocation(camera_, "lensSlot");
        if (block == GL_INVALID_INDEX || lensSlotLoc_ < 0) {
            setError("Camera std140 lens UBO unavailable");
            return false;
        }
        glUniformBlockBinding(camera_, block, kLensBindingPoint);
        glGenBuffers(1, &lensUbo_);
        if (!lensUbo_) {
            setError("Cannot allocate lens UBO");
            return false;
        }
        glBindBuffer(GL_UNIFORM_BUFFER, lensUbo_);
        glBufferData(GL_UNIFORM_BUFFER, kLensSlotCount * 3 * 4 * sizeof(float), nullptr, GL_DYNAMIC_DRAW);
        glBindBuffer(GL_UNIFORM_BUFFER, 0);
        glBindBufferBase(GL_UNIFORM_BUFFER, kLensBindingPoint, lensUbo_);
        updateLenses({});
    } else {
        inverseZoom_ = glGetUniformLocation(camera_, "inverseZoom");
        distortion_ = glGetUniformLocation(camera_, "distortion");
        lens_ = glGetUniformLocation(camera_, "lens");
        if (inverseZoom_ < 0 || distortion_ < 0 || lens_ < 0) {
            setError("Camera lens uniforms unavailable");
            return false;
        }
    }

    // Resident static VBO holds kBlit (vertices 0..3) and kComposite[0..3] (vertices 4..19).
    InterleavedVertex staticVerts[5][4]{};
    packQuad(geometry::kBlit, staticVerts[0]);
    for (int i = 0; i < kCameraCount; ++i) packQuad(geometry::kComposite[i], staticVerts[i + 1]);

    glGenBuffers(1, &staticVbo_);
    glGenBuffers(1, &dynamicVbo_);
    if (!staticVbo_ || !dynamicVbo_) {
        setError("Cannot allocate scene VBOs");
        return false;
    }
    glBindBuffer(GL_ARRAY_BUFFER, staticVbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(staticVerts), staticVerts, GL_STATIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, dynamicVbo_);
    glBufferData(GL_ARRAY_BUFFER, 4 * sizeof(InterleavedVertex), nullptr, GL_DYNAMIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, 0);

    if (clientVersion_ >= 3) {
        glGenVertexArrays(1, &staticVao_);
        glGenVertexArrays(1, &dynamicVao_);
        if (!staticVao_ || !dynamicVao_) {
            setError("Cannot allocate scene VAOs");
            return false;
        }
        glBindVertexArray(staticVao_);
        glBindBuffer(GL_ARRAY_BUFFER, staticVbo_);
        setupInterleavedAttribs();
        glBindVertexArray(dynamicVao_);
        glBindBuffer(GL_ARRAY_BUFFER, dynamicVbo_);
        setupInterleavedAttribs();
        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    glClearColor(0, 0, 0, 1);
    return glOk("initialize camera programs");
}

void SceneProgram::release() {
    if (staticVao_) glDeleteVertexArrays(1, &staticVao_);
    if (dynamicVao_) glDeleteVertexArrays(1, &dynamicVao_);
    if (staticVbo_) glDeleteBuffers(1, &staticVbo_);
    if (dynamicVbo_) glDeleteBuffers(1, &dynamicVbo_);
    if (lensUbo_) glDeleteBuffers(1, &lensUbo_);
    if (lensLut_) glDeleteTextures(1, &lensLut_);
    if (camera_) glDeleteProgram(camera_);
    if (offline_) glDeleteProgram(offline_);
    staticVao_ = dynamicVao_ = staticVbo_ = dynamicVbo_ = lensUbo_ = lensLut_ = camera_ = offline_ = 0;
    useLut_ = useUbo_ = false;
    uploadedLutLayers_ = {};
}

void SceneProgram::updateLenses(const LensTable& table) {
    activeLensSlot_ = -2;
    if (useLut_ && lensLut_) {
        FisheyeLutLayer scratchLayer{};
        bool bound = false;
        for (int slot = 0; slot < kActiveLensSlots; ++slot) {
            const auto& next = table[slot];
            if (next.inverseZoom <= 0.f) {
                appliedLenses_[slot] = next;
                continue;
            }
            if (uploadedLutLayers_[slot] && appliedLenses_[slot] == next) continue;
            if (!bound) {
                glActiveTexture(GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_2D_ARRAY, lensLut_);
                glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
                bound = true;
            }
            buildFisheyeLutLayer(next, scratchLayer);
            glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, slot,
                            kFisheyeLutSize, kFisheyeLutSize, 1,
                            GL_RG, GL_HALF_FLOAT, scratchLayer.data());
            appliedLenses_[slot] = next;
            uploadedLutLayers_[slot] = true;
        }
        if (bound) glActiveTexture(GL_TEXTURE0);
        return;
    }
    if (!useUbo_ || !lensUbo_) return;
    // std140 vec4[27]: 3 vec4s per profile (distortion, lens, vec4(inverseZoom, 0, 0, 0)).
    std::array<float, kLensSlotCount * 12> std140Data{};
    for (int i = 0; i < kLensSlotCount; ++i) {
        float* dst = std140Data.data() + i * 12;
        const auto& src = table[i];
        std::memcpy(dst, src.distortion, 4 * sizeof(float));
        std::memcpy(dst + 4, src.lens, 4 * sizeof(float));
        dst[8] = src.inverseZoom;
    }
    glBindBuffer(GL_UNIFORM_BUFFER, lensUbo_);
    if (auto* mapped = glMapBufferRange(GL_UNIFORM_BUFFER, 0, sizeof(std140Data),
                                        GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT)) {
        std::memcpy(mapped, std140Data.data(), sizeof(std140Data));
        glUnmapBuffer(GL_UNIFORM_BUFFER);
    } else {
        glBufferSubData(GL_UNIFORM_BUFFER, 0, sizeof(std140Data), std140Data.data());
    }
    glBindBuffer(GL_UNIFORM_BUFFER, 0);
    glBindBufferBase(GL_UNIFORM_BUFFER, kLensBindingPoint, lensUbo_);
}

void SceneProgram::bindGeometry(GLuint vao, GLuint vbo) const {
    if (clientVersion_ >= 3) {
        glBindVertexArray(vao);
    } else {
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        setupInterleavedAttribs();
    }
}

void SceneProgram::unbindGeometry() const {
    if (clientVersion_ >= 3) glBindVertexArray(0);
    else glBindBuffer(GL_ARRAY_BUFFER, 0);
}

void SceneProgram::applyLens(int lensSlot, const LensUniforms& profile) {
    if (useLut_) {
        const int layer = (profile.inverseZoom > 0.f && lensSlot >= 0 && lensSlot < kActiveLensSlots)
            ? lensSlot
            : -1;
        if (activeLensSlot_ != layer) {
            glUniform1i(lensLayerLoc_, layer);
            activeLensSlot_ = layer;
        }
        return;
    }
    if (useUbo_) {
        if (activeLensSlot_ != lensSlot) {
            glUniform1i(lensSlotLoc_, lensSlot);
            activeLensSlot_ = lensSlot;
        }
        return;
    }
    glUniform1f(inverseZoom_, profile.inverseZoom);
    if (profile.inverseZoom > 0) {
        glUniform4fv(distortion_, 1, profile.distortion);
        glUniform4fv(lens_, 1, profile.lens);
    }
}

void SceneProgram::offlineBlit() {
    glUseProgram(offline_);
    bindGeometry(staticVao_, staticVbo_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    unbindGeometry();
}

void SceneProgram::previewCamera(GLuint texture, const geometry::Quad& quad, int lensSlot,
                                 const LensUniforms& profile) {
    InterleavedVertex verts[4]{};
    packQuad(quad, verts);
    glBindBuffer(GL_ARRAY_BUFFER, dynamicVbo_);
    if (clientVersion_ >= 3) {
        if (auto* mapped = glMapBufferRange(GL_ARRAY_BUFFER, 0, sizeof(verts),
                                            GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT)) {
            std::memcpy(mapped, verts, sizeof(verts));
            glUnmapBuffer(GL_ARRAY_BUFFER);
        } else {
            glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(verts), verts);
        }
    } else {
        glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(verts), verts);
    }
    glBindBuffer(GL_ARRAY_BUFFER, 0);

    glUseProgram(camera_);
    glBindTexture(target_, texture);
    applyLens(lensSlot, profile);
    bindGeometry(dynamicVao_, dynamicVbo_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    unbindGeometry();
}

void SceneProgram::render(const CameraImages& images) {
    glClear(GL_COLOR_BUFFER_BIT);
    bindGeometry(staticVao_, staticVbo_);
    GLuint activeProgram = 0;
    for (int i = 0; i < kCameraCount; ++i) {
        const auto& input = images[i];
        const GLint firstVertex = (i + 1) * 4;
        if (input.online) {
            if (activeProgram != camera_) {
                glUseProgram(camera_);
                activeProgram = camera_;
            }
            glBindTexture(target_, input.texture);
            applyLens(input.lensSlot, input.profile);
        } else if (activeProgram != offline_) {
            glUseProgram(offline_);
            activeProgram = offline_;
        }
        glDrawArrays(GL_TRIANGLE_STRIP, firstVertex, 4);
    }
    unbindGeometry();
}

}  // namespace evcam
