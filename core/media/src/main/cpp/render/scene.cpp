#include "scene.h"

#include <GLES2/gl2ext.h>

namespace evcam {
namespace {

constexpr char kVertex[] = R"(
attribute vec2 position;
attribute vec2 uv;
varying mediump vec2 imageUV;
void main() {
    gl_Position = vec4(position, 0.0, 1.0);
    imageUV = uv;
})";

constexpr char kCamera[] = R"(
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

constexpr char kOffline[] = R"(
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

constexpr char kTexture[] = R"(
precision mediump float;
varying mediump vec2 imageUV;
uniform sampler2D image;
void main() {
    gl_FragColor = texture2D(image, imageUV);
})";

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

GLuint textureProgram() {
    const GLuint vertex = compile(GL_VERTEX_SHADER, kVertex);
    if (!vertex) return 0;
    const GLuint program = link(vertex, kTexture);
    glDeleteShader(vertex);
    return program;
}

LensUniforms LensUniforms::from(const Lens& source) {
    if (!source.enabled) return {};
    const float zoom = source.zoom > .01f ? source.zoom : 1.f;
    const float fx = source.fx > 1 ? source.fx : 1920.f;
    const float fy = source.fy > 1 ? source.fy : 1536.f;
    const float width = source.sourceWidth > 1 ? source.sourceWidth : 1920.f;
    const float height = source.sourceHeight > 1 ? source.sourceHeight : 1536.f;
    return {1 / zoom, {source.k1, source.k2, source.k3, source.k4},
            {source.centerX, source.centerY, width / fx, height / fy}};
}

bool SceneProgram::initialize(GLenum target) {
    target_ = target;
    const auto vertex = compile(GL_VERTEX_SHADER, kVertex);
    if (!vertex) return false;
    // Some GLES translators identify external samplers before preprocessing.
    // The encoder shader must not contain an OES declaration, even in a disabled branch.
    const auto prefix = target == GL_TEXTURE_EXTERNAL_OES ?
        "#extension GL_OES_EGL_image_external : require\nuniform lowp samplerExternalOES image;\n" :
        "uniform lowp sampler2D image;\n";
    camera_ = link(vertex, kCamera, prefix);
    if (camera_) offline_ = link(vertex, kOffline);
    glDeleteShader(vertex);
    if (!offline_) return false;
    inverseZoom_ = glGetUniformLocation(camera_, "inverseZoom");
    distortion_ = glGetUniformLocation(camera_, "distortion");
    lens_ = glGetUniformLocation(camera_, "lens");
    if (inverseZoom_ < 0 || distortion_ < 0 || lens_ < 0) {
        setError("Camera lens uniforms unavailable");
        return false;
    }
    glEnableVertexAttribArray(kPosition);
    glEnableVertexAttribArray(kUv);
    glClearColor(0, 0, 0, 1);
    return glOk("initialize camera programs");
}

void SceneProgram::release() {
    if (camera_) glDeleteProgram(camera_);
    if (offline_) glDeleteProgram(offline_);
}

void SceneProgram::camera(GLuint texture, const geometry::Quad& quad, const LensUniforms& profile) const {
    glUseProgram(camera_);
    glBindTexture(target_, texture);
    glUniform1f(inverseZoom_, profile.inverseZoom);
    if (profile.inverseZoom > 0) {
        glUniform4fv(distortion_, 1, profile.distortion);
        glUniform4fv(lens_, 1, profile.lens);
    }
    evcam::draw(quad);
}

void SceneProgram::offline(const geometry::Quad& quad) const {
    glUseProgram(offline_);
    evcam::draw(quad);
}

void SceneProgram::render(const CameraImages& images) const {
    glClear(GL_COLOR_BUFFER_BIT);
    for (int i = 0; i < kCameraCount; ++i) {
        const auto& input = images[i];
        if (input.online) camera(input.texture, geometry::kComposite[i], input.profile);
        else offline(geometry::kComposite[i]);
    }
}

}  // namespace evcam
