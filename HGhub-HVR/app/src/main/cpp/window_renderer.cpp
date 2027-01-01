#include "window_renderer.h"

#include <android/log.h>
#include <algorithm>
#include <cstdio>
#include <vector>

namespace {
constexpr const char* kTag = "PulsarHomeRender";
constexpr float kPi = 3.14159265358979323846f;

const char* kVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uViewProj;
uniform mat4 uModel;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = uViewProj * uModel * vec4(aPos, 1.0);
}
)";

// 外部纹理（SurfaceTexture）采样：uTexMatrix 来自 SurfaceTexture.getTransformMatrix，
// 与 PULSAR vr_engine.cpp 中 setWindowTexMatrix 的用法一致，负责裁剪/旋转/纵向翻转。
// uStereo / uEye 完成 SBS（左右）与 OU（上下）分眼裁剪：
//   1/2 = 左右分屏（SBS）  3/4 = 上下分屏（OU）
const char* kQuadFragmentShader = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
uniform float uHasFrame;
uniform int uStereo;
uniform float uEye;
uniform sampler2D uDepthTex;
uniform int uDepth3d;
uniform float uDepthShift;
uniform float uDepthConv;
uniform vec2 uCropScale;
uniform vec2 uFlip;
uniform int uRotateQ;
uniform vec3 uColorGain;
uniform float uSaturation;
uniform vec3 uTempTint;
in vec2 vUv;
out vec4 outColor;
void main() {
    vec3 color = vec3(0.035, 0.043, 0.06);
    vec2 euv = vUv;
    if (uDepth3d != 0) {
        // 2D 转 3D：按估深结果给左右眼相反的采样偏移（近处视差更大）。
        float d = texture(uDepthTex, clamp(euv, 0.0, 1.0)).r;
        float off = (d - uDepthConv) * uDepthShift;
        euv.x = clamp(euv.x + (uEye > 0.5 ? off : -off), 0.0, 1.0);
    }
    vec2 uv = euv;
    if (uStereo == 1 || uStereo == 2) {
        uv.x = uv.x * 0.5 + uEye * 0.5;
    } else if (uStereo == 3 || uStereo == 4) {
        uv.y = uv.y * 0.5 + (1.0 - uEye) * 0.5;
    }
    if (uHasFrame > 0.5) {
        vec2 tuv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
        // 16:9 去黑边：按源宽高比裁掉左右或上下黑边
        tuv = (tuv - 0.5) * uCropScale + 0.5;
        if (uFlip.x > 0.5) tuv.x = 1.0 - tuv.x;
        if (uFlip.y > 0.5) tuv.y = 1.0 - tuv.y;
        // 顺时针旋转 90° × uRotateQ
        if (uRotateQ == 1) tuv = vec2(1.0 - tuv.y, tuv.x);
        else if (uRotateQ == 2) tuv = vec2(1.0 - tuv.x, 1.0 - tuv.y);
        else if (uRotateQ == 3) tuv = vec2(tuv.y, 1.0 - tuv.x);
        color = texture(uTex, clamp(tuv, 0.0, 1.0)).rgb;
        // 亮度 / 对比 / 饱和度 / 色温
        color = (color - 0.5) * uColorGain.y + 0.5;
        color *= uColorGain.x;
        float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
        color = mix(vec3(luma), color, uSaturation);
        color *= uTempTint;
        color = clamp(color, 0.0, 1.0);
    }
    outColor = vec4(color, 1.0);
}
)";

// 全景球面：vDir 为球面上一点（模型矩阵只做等比缩放，方向不变）。
const char* kPanoVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uViewProj;
uniform mat4 uModel;
out vec3 vDir;
void main() {
    vDir = aPos;
    gl_Position = uViewProj * uModel * vec4(aPos, 1.0);
}
)";

// 等距柱状（equirect）采样：
//   yaw = atan2(x, -z)，pitch = asin(y)
//   VR180（5/6）：水平覆盖 180°，VR360（7/8）：水平覆盖 360°
//   SBS（5/7）按左右两眼各取一半；单眼（6/8）全幅
const char* kPanoFragmentShader = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
uniform float uHasFrame;
uniform int uStereo;
uniform float uEye;
in vec3 vDir;
out vec4 outColor;
const float PI = 3.14159265358979323846;
void main() {
    vec3 d = normalize(vDir);
    float yaw = atan(d.x, -d.z);
    float pitch = asin(clamp(d.y, -1.0, 1.0));
    bool is180 = (uStereo == 5 || uStereo == 6);
    bool isSbs = (uStereo == 5 || uStereo == 7);
    float u = is180 ? (yaw / PI + 0.5) : (yaw / (2.0 * PI) + 0.5);
    float v = 0.5 + pitch / PI;
    vec3 color = vec3(0.02, 0.025, 0.035);
    if (uHasFrame > 0.5 && u >= 0.0 && u <= 1.0 && v >= 0.0 && v <= 1.0) {
        float su = isSbs ? (u * 0.5 + uEye * 0.5) : u;
        color = texture(uTex, (uTexMatrix * vec4(su, v, 0.0, 1.0)).xy).rgb;
    }
    outColor = vec4(color, 1.0);
}
)";

const char* kColorFragmentShader = R"(#version 300 es
precision mediump float;
uniform vec4 uColor;
out vec4 outColor;
void main() {
    outColor = uColor;
}
)";

// 住视准星：视空间公告板（billboard），始终正对眼睛，不随窗口曲率变形。
const char* kGazeVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uView;
uniform mat4 uProj;
uniform vec3 uCenter;
uniform float uSize;
out vec2 vLocal;
void main() {
    vLocal = aPos.xy * 2.0;
    vec4 viewPos = uView * vec4(uCenter, 1.0);
    viewPos.xy += aPos.xy * uSize;
    gl_Position = uProj * viewPos;
}
)";

// 外环 + 中心点 + 驻留进度弧：以正上方为 0，顺时针方向填充 progress（0..1）。
const char* kGazeFragmentShader = R"(#version 300 es
precision mediump float;
uniform float uAlpha;
uniform float uProgress;
in vec2 vLocal;
out vec4 outColor;
void main() {
    float r = length(vLocal);
    float dotMask = 1.0 - smoothstep(0.10, 0.16, r);
    float ringMask = smoothstep(0.58, 0.63, r) * (1.0 - smoothstep(0.78, 0.83, r));
    float ang = atan(vLocal.x, vLocal.y);
    if (ang < 0.0) ang += 6.28318530718;
    float frac = ang / 6.28318530718;
    float filled = (uProgress > 0.001 && frac <= uProgress) ? 1.0 : 0.0;
    float progMask = filled * smoothstep(0.52, 0.57, r) * (1.0 - smoothstep(0.86, 0.92, r));
    float alpha = max(dotMask, max(ringMask * 0.55, progMask));
    vec3 base = vec3(0.62, 0.94, 1.0);
    vec3 accent = vec3(0.35, 1.0, 0.80);
    vec3 col = mix(base, accent, step(0.5, progMask));
    if (alpha < 0.004) discard;
    outColor = vec4(col, alpha * uAlpha);
}
)";

// 头前 HUD（VR 设置菜单 / 外挂字幕）：Canvas 像素左上角原点，这里把 UV 的 V 翻转。
const char* kHudVertexShader = R"(#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uViewProj;
uniform mat4 uModel;
out vec2 vUv;
void main() {
    vUv = vec2(aUv.x, 1.0 - aUv.y);
    gl_Position = uViewProj * uModel * vec4(aPos, 1.0);
}
)";

const char* kHudFragmentShader = R"(#version 300 es
precision mediump float;
uniform sampler2D uTex;
uniform float uAlpha;
in vec2 vUv;
out vec4 outColor;
void main() {
    vec4 c = texture(uTex, clamp(vUv, 0.0, 1.0));
    float a = c.a * uAlpha;
    if (a < 0.004) discard;
    outColor = vec4(c.rgb, a);
}
)";

const float kQuadVertices[] = {
    // x, y, z, u, v
    -0.5f, -0.5f, 0.0f, 0.0f, 0.0f,
     0.5f, -0.5f, 0.0f, 1.0f, 0.0f,
     0.5f,  0.5f, 0.0f, 1.0f, 1.0f,
    -0.5f,  0.5f, 0.0f, 0.0f, 1.0f,
};

const unsigned short kQuadIndices[] = {0, 1, 2, 0, 2, 3};

// 窗口按水平方向细分：曲率会改变几何，直线（曲率为 0）时退化为平面四边形。
constexpr int kWindowCols = 48;
}  // namespace

void windowCenter(const WindowLayout& layout, float* x, float* y, float* z) {
    const float ce = cosf(layout.elevation);
    const float se = sinf(layout.elevation);
    const float sy = sinf(layout.yaw);
    const float cy = cosf(layout.yaw);
    const float d = layout.distance;
    // R_y(yaw) * R_x(elevation) * (0, 0, -d)
    *x = -d * ce * sy;
    *y = d * se;
    *z = -d * ce * cy;
}

Mat4 windowModelMatrix(const WindowLayout& layout) {
    float cx, cy, cz;
    windowCenter(layout, &cx, &cy, &cz);
    return mat4Multiply(mat4Translation(cx, cy, cz),
                        mat4Multiply(mat4RotationY(layout.yaw),
                                     mat4RotationX(layout.elevation)));
}

ScreenBarLayout screenBarLayout(const WindowLayout& layout, float barAspect) {
    ScreenBarLayout bar;
    // 条宽跟随窗口宽度（略窄一点，视觉上在屏幕正下方），高度由纹理宽高比决定。
    bar.width = std::clamp(layout.width * 0.9f, 0.7f, 2.6f);
    const float aspect = barAspect > 0.5f ? barAspect : 6.0f;
    bar.height = bar.width / aspect;
    bar.gap = 0.07f;
    return bar;
}

Mat4 hudModelMatrix(const XrVector3f& headPos, const XrQuaternionf& headOri,
                    const HudPlane& plane) {
    XrVector3f right, up, forward;
    const XrVector3f axisX{1.0f, 0.0f, 0.0f};
    const XrVector3f axisY{0.0f, 1.0f, 0.0f};
    const XrVector3f axisForward{0.0f, 0.0f, -1.0f};
    xrRotateVector(headOri, axisX, &right);
    xrRotateVector(headOri, axisY, &up);
    xrRotateVector(headOri, axisForward, &forward);
    Mat4 r{};
    r.m[0] = right.x * plane.width;
    r.m[1] = right.y * plane.width;
    r.m[2] = right.z * plane.width;
    r.m[4] = up.x * plane.height;
    r.m[5] = up.y * plane.height;
    r.m[6] = up.z * plane.height;
    r.m[8] = forward.x;
    r.m[9] = forward.y;
    r.m[10] = forward.z;
    r.m[12] = headPos.x + forward.x * plane.distance + up.x * plane.offsetY;
    r.m[13] = headPos.y + forward.y * plane.distance + up.y * plane.offsetY;
    r.m[14] = headPos.z + forward.z * plane.distance + up.z * plane.offsetY;
    r.m[15] = 1.0f;
    return r;
}

bool hudHitTest(const XrVector3f& headPos, const XrQuaternionf& headOri,
                const HudPlane& plane, const PointerRay& ray, float* u, float* v,
                XrVector3f* hitPoint) {
    if (!ray.valid) return false;
    XrVector3f right, up, forward;
    const XrVector3f axisX{1.0f, 0.0f, 0.0f};
    const XrVector3f axisY{0.0f, 1.0f, 0.0f};
    const XrVector3f axisForward{0.0f, 0.0f, -1.0f};
    xrRotateVector(headOri, axisX, &right);
    xrRotateVector(headOri, axisY, &up);
    xrRotateVector(headOri, axisForward, &forward);
    const auto dot = [](const XrVector3f& a, const XrVector3f& b) {
        return a.x * b.x + a.y * b.y + a.z * b.z;
    };
    const XrVector3f rel{ray.origin.x - headPos.x, ray.origin.y - headPos.y,
                         ray.origin.z - headPos.z};
    const float originForward = dot(rel, forward);
    const float dirForward = dot(ray.direction, forward);
    if (fabsf(dirForward) < 1e-4f) return false;
    const float t = (plane.distance - originForward) / dirForward;
    if (t <= 0.0f) return false;
    const float hx = dot(rel, right) + dot(ray.direction, right) * t;
    const float hy = dot(rel, up) + dot(ray.direction, up) * t - plane.offsetY;
    const float uu = hx / plane.width + 0.5f;
    const float vv = 0.5f - hy / plane.height;
    if (uu < 0.0f || uu > 1.0f || vv < 0.0f || vv > 1.0f) return false;
    if (u != nullptr) *u = uu;
    if (v != nullptr) *v = vv;
    if (hitPoint != nullptr) {
        hitPoint->x = ray.origin.x + ray.direction.x * t;
        hitPoint->y = ray.origin.y + ray.direction.y * t;
        hitPoint->z = ray.origin.z + ray.direction.z * t;
    }
    return true;
}

GLuint WindowRenderer::compileShader(GLenum type, const char* source) {
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint ok = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (ok != GL_TRUE) {
        char log[512] = {0};
        glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
        __android_log_print(ANDROID_LOG_ERROR, kTag, "shader compile failed: %s", log);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

GLuint WindowRenderer::createProgram(const char* vertexSource, const char* fragmentSource) {
    GLuint vs = compileShader(GL_VERTEX_SHADER, vertexSource);
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, fragmentSource);
    if (vs == 0 || fs == 0) {
        if (vs != 0) glDeleteShader(vs);
        if (fs != 0) glDeleteShader(fs);
        return 0;
    }
    GLuint program = glCreateProgram();
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = GL_FALSE;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    if (ok != GL_TRUE) {
        char log[512] = {0};
        glGetProgramInfoLog(program, sizeof(log), nullptr, log);
        __android_log_print(ANDROID_LOG_ERROR, kTag, "program link failed: %s", log);
        glDeleteProgram(program);
        return 0;
    }
    return program;
}

bool WindowRenderer::init() {
    quadProgram_ = createProgram(kVertexShader, kQuadFragmentShader);
    panoProgram_ = createProgram(kPanoVertexShader, kPanoFragmentShader);
    colorProgram_ = createProgram(kVertexShader, kColorFragmentShader);
    gazeProgram_ = createProgram(kGazeVertexShader, kGazeFragmentShader);
    hudProgram_ = createProgram(kHudVertexShader, kHudFragmentShader);
    if (quadProgram_ == 0 || panoProgram_ == 0 || colorProgram_ == 0 ||
        gazeProgram_ == 0 || hudProgram_ == 0) {
        return false;
    }

    uViewProjQuad_ = glGetUniformLocation(quadProgram_, "uViewProj");
    uModelQuad_ = glGetUniformLocation(quadProgram_, "uModel");
    uTexMatrix_ = glGetUniformLocation(quadProgram_, "uTexMatrix");
    uTex_ = glGetUniformLocation(quadProgram_, "uTex");
    uHasFrame_ = glGetUniformLocation(quadProgram_, "uHasFrame");
    uEyeQuad_ = glGetUniformLocation(quadProgram_, "uEye");
    uStereoQuad_ = glGetUniformLocation(quadProgram_, "uStereo");
    uDepthTex_ = glGetUniformLocation(quadProgram_, "uDepthTex");
    uDepth3d_ = glGetUniformLocation(quadProgram_, "uDepth3d");
    uDepthShift_ = glGetUniformLocation(quadProgram_, "uDepthShift");
    uDepthConv_ = glGetUniformLocation(quadProgram_, "uDepthConv");
    uCropScale_ = glGetUniformLocation(quadProgram_, "uCropScale");
    uFlip_ = glGetUniformLocation(quadProgram_, "uFlip");
    uRotateQ_ = glGetUniformLocation(quadProgram_, "uRotateQ");
    uColorGain_ = glGetUniformLocation(quadProgram_, "uColorGain");
    uSaturation_ = glGetUniformLocation(quadProgram_, "uSaturation");
    uTempTint_ = glGetUniformLocation(quadProgram_, "uTempTint");

    uViewProjPano_ = glGetUniformLocation(panoProgram_, "uViewProj");
    uModelPano_ = glGetUniformLocation(panoProgram_, "uModel");
    uTexMatrixPano_ = glGetUniformLocation(panoProgram_, "uTexMatrix");
    uTexPano_ = glGetUniformLocation(panoProgram_, "uTex");
    uHasFramePano_ = glGetUniformLocation(panoProgram_, "uHasFrame");
    uEyePano_ = glGetUniformLocation(panoProgram_, "uEye");
    uStereoPano_ = glGetUniformLocation(panoProgram_, "uStereo");

    uViewProjColor_ = glGetUniformLocation(colorProgram_, "uViewProj");
    uModelColor_ = glGetUniformLocation(colorProgram_, "uModel");
    uColor_ = glGetUniformLocation(colorProgram_, "uColor");

    uViewGaze_ = glGetUniformLocation(gazeProgram_, "uView");
    uProjGaze_ = glGetUniformLocation(gazeProgram_, "uProj");
    uCenterGaze_ = glGetUniformLocation(gazeProgram_, "uCenter");
    uSizeGaze_ = glGetUniformLocation(gazeProgram_, "uSize");
    uAlphaGaze_ = glGetUniformLocation(gazeProgram_, "uAlpha");
    uProgressGaze_ = glGetUniformLocation(gazeProgram_, "uProgress");

    uViewPropHud_ = glGetUniformLocation(hudProgram_, "uViewProj");
    uModelHud_ = glGetUniformLocation(hudProgram_, "uModel");
    uTexHud_ = glGetUniformLocation(hudProgram_, "uTex");
    uAlphaHud_ = glGetUniformLocation(hudProgram_, "uAlpha");

    // 光标四边形（单位尺寸）
    glGenVertexArrays(1, &quadVao_);
    glGenBuffers(1, &quadVbo_);
    glGenBuffers(1, &quadEbo_);
    glBindVertexArray(quadVao_);
    glBindBuffer(GL_ARRAY_BUFFER, quadVbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kQuadVertices), kQuadVertices, GL_STATIC_DRAW);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, quadEbo_);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(kQuadIndices), kQuadIndices, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), nullptr);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float),
                          reinterpret_cast<const void*>(3 * sizeof(float)));

    // 窗口网格（顶点/索引内容在 rebuildWindowMesh 中填写）
    glGenVertexArrays(1, &windowVao_);
    glGenBuffers(1, &windowVbo_);
    glGenBuffers(1, &windowEbo_);
    glBindVertexArray(windowVao_);
    glBindBuffer(GL_ARRAY_BUFFER, windowVbo_);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), nullptr);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float),
                          reinterpret_cast<const void*>(3 * sizeof(float)));

    // 全景球面
    glGenVertexArrays(1, &sphereVao_);
    glGenBuffers(1, &sphereVbo_);
    glGenBuffers(1, &sphereEbo_);
    glBindVertexArray(sphereVao_);
    glBindBuffer(GL_ARRAY_BUFFER, sphereVbo_);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 3 * sizeof(float), nullptr);
    glDisableVertexAttribArray(1);

    // 射线（两条 GL_LINES）
    glGenVertexArrays(1, &lineVao_);
    glGenBuffers(1, &lineVbo_);
    glBindVertexArray(lineVao_);
    glBindBuffer(GL_ARRAY_BUFFER, lineVbo_);
    glBufferData(GL_ARRAY_BUFFER, 4 * 3 * sizeof(float), nullptr, GL_DYNAMIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 3 * sizeof(float), nullptr);
    glDisableVertexAttribArray(1);

    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    return true;
}

void WindowRenderer::shutdown() {
    if (quadProgram_ != 0) glDeleteProgram(quadProgram_);
    if (panoProgram_ != 0) glDeleteProgram(panoProgram_);
    if (colorProgram_ != 0) glDeleteProgram(colorProgram_);
    if (gazeProgram_ != 0) glDeleteProgram(gazeProgram_);
    if (hudProgram_ != 0) glDeleteProgram(hudProgram_);
    if (quadVao_ != 0) glDeleteVertexArrays(1, &quadVao_);
    if (quadVbo_ != 0) glDeleteBuffers(1, &quadVbo_);
    if (quadEbo_ != 0) glDeleteBuffers(1, &quadEbo_);
    if (windowVao_ != 0) glDeleteVertexArrays(1, &windowVao_);
    if (windowVbo_ != 0) glDeleteBuffers(1, &windowVbo_);
    if (windowEbo_ != 0) glDeleteBuffers(1, &windowEbo_);
    if (sphereVao_ != 0) glDeleteVertexArrays(1, &sphereVao_);
    if (sphereVbo_ != 0) glDeleteBuffers(1, &sphereVbo_);
    if (sphereEbo_ != 0) glDeleteBuffers(1, &sphereEbo_);
    if (lineVao_ != 0) glDeleteVertexArrays(1, &lineVao_);
    if (lineVbo_ != 0) glDeleteBuffers(1, &lineVbo_);
    quadProgram_ = panoProgram_ = colorProgram_ = gazeProgram_ = hudProgram_ = 0;
    quadVao_ = quadVbo_ = quadEbo_ = 0;
    windowVao_ = windowVbo_ = windowEbo_ = 0;
    sphereVao_ = sphereVbo_ = sphereEbo_ = 0;
    sphereIndexCount_ = 0;
    sphereReady_ = false;
    lineVao_ = lineVbo_ = 0;
    cachedWidth_ = cachedAspect_ = cachedCurvature_ = -1.0f;
}

void WindowRenderer::rebuildWindowMesh(const WindowLayout& layout) {
    if (layout.width == cachedWidth_ && layout.aspect == cachedAspect_ &&
        layout.curvature == cachedCurvature_) {
        return;
    }
    cachedWidth_ = layout.width;
    cachedAspect_ = layout.aspect;
    cachedCurvature_ = layout.curvature;

    const float halfHeight = 0.5f * layout.width / layout.aspect;
    const float curvature = std::max(0.0f, std::min(1.0f, layout.curvature));
    // 曲率 → 半张角：0 为平面，1 为 180° 圆柱面
    const float halfAngle = curvature * (kPi * 0.5f);
    const float radius = halfAngle > 1e-4f ? layout.width / (2.0f * halfAngle) : 0.0f;

    std::vector<float> vertices;
    vertices.reserve((kWindowCols + 1) * 2 * 5);
    for (int row = 0; row < 2; ++row) {
        const float v = static_cast<float>(row);
        const float y = (v - 0.5f) * 2.0f * halfHeight;
        for (int col = 0; col <= kWindowCols; ++col) {
            const float u = static_cast<float>(col) / static_cast<float>(kWindowCols);
            float px, pz;
            if (radius > 0.0f) {
                const float phi = (u - 0.5f) * 2.0f * halfAngle;
                px = radius * sinf(phi);
                pz = radius * (1.0f - cosf(phi));
            } else {
                px = (u - 0.5f) * layout.width;
                pz = 0.0f;
            }
            vertices.push_back(px);
            vertices.push_back(y);
            vertices.push_back(pz);
            vertices.push_back(u);
            vertices.push_back(v);
        }
    }

    std::vector<unsigned short> indices;
    indices.reserve(kWindowCols * 6);
    const int stride = kWindowCols + 1;
    for (int col = 0; col < kWindowCols; ++col) {
        const unsigned short i0 = static_cast<unsigned short>(col);
        const unsigned short i1 = static_cast<unsigned short>(col + 1);
        const unsigned short i2 = static_cast<unsigned short>(stride + col + 1);
        const unsigned short i3 = static_cast<unsigned short>(stride + col);
        indices.push_back(i0);
        indices.push_back(i1);
        indices.push_back(i2);
        indices.push_back(i0);
        indices.push_back(i2);
        indices.push_back(i3);
    }
    windowIndexCount_ = static_cast<int>(indices.size());

    glBindVertexArray(windowVao_);
    glBindBuffer(GL_ARRAY_BUFFER, windowVbo_);
    glBufferData(GL_ARRAY_BUFFER,
                 static_cast<GLsizeiptr>(vertices.size() * sizeof(float)), vertices.data(),
                 GL_DYNAMIC_DRAW);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, windowEbo_);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER,
                 static_cast<GLsizeiptr>(indices.size() * sizeof(unsigned short)), indices.data(),
                 GL_DYNAMIC_DRAW);
    glBindVertexArray(0);
}

void WindowRenderer::ensureSphereMesh() {
    if (sphereReady_) return;
    constexpr int kLon = 48;
    constexpr int kLat = 24;
    std::vector<float> vertices;
    std::vector<unsigned short> indices;
    for (int lat = 0; lat <= kLat; ++lat) {
        const float theta = static_cast<float>(lat) / static_cast<float>(kLat) * kPi;  // 0..pi
        const float sy = cosf(theta);
        const float sr = sinf(theta);
        for (int lon = 0; lon <= kLon; ++lon) {
            const float phi = static_cast<float>(lon) / static_cast<float>(kLon) * 2.0f * kPi;
            // 单位球：y 向上，phi=0 指向 -Z（正前方）
            vertices.push_back(sr * sinf(phi));
            vertices.push_back(sy);
            vertices.push_back(-sr * cosf(phi));
        }
    }
    const int stride = kLon + 1;
    for (int lat = 0; lat < kLat; ++lat) {
        for (int lon = 0; lon < kLon; ++lon) {
            const unsigned short i0 = static_cast<unsigned short>(lat * stride + lon);
            const unsigned short i1 = static_cast<unsigned short>(i0 + 1);
            const unsigned short i2 = static_cast<unsigned short>(i0 + stride);
            const unsigned short i3 = static_cast<unsigned short>(i2 + 1);
            indices.push_back(i0);
            indices.push_back(i2);
            indices.push_back(i1);
            indices.push_back(i1);
            indices.push_back(i2);
            indices.push_back(i3);
        }
    }
    sphereIndexCount_ = static_cast<int>(indices.size());
    glBindVertexArray(sphereVao_);
    glBindBuffer(GL_ARRAY_BUFFER, sphereVbo_);
    glBufferData(GL_ARRAY_BUFFER,
                 static_cast<GLsizeiptr>(vertices.size() * sizeof(float)), vertices.data(),
                 GL_STATIC_DRAW);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, sphereEbo_);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER,
                 static_cast<GLsizeiptr>(indices.size() * sizeof(unsigned short)), indices.data(),
                 GL_STATIC_DRAW);
    glBindVertexArray(0);
    sphereReady_ = true;
}

void WindowRenderer::drawWindow(const Mat4& viewProj,
                                const WindowLayout& layout,
                                int eye,
                                GLuint externalTexture,
                                const float texMatrix[16],
                                bool hasFrame) {
    rebuildWindowMesh(layout);
    const Mat4 model = windowModelMatrix(layout);

    glUseProgram(quadProgram_);
    glUniformMatrix4fv(uViewProjQuad_, 1, GL_FALSE, viewProj.m);
    glUniformMatrix4fv(uModelQuad_, 1, GL_FALSE, model.m);
    glUniformMatrix4fv(uTexMatrix_, 1, GL_FALSE, texMatrix);
    glUniform1f(uHasFrame_, hasFrame ? 1.0f : 0.0f);
    glUniform1i(uStereoQuad_, layout.stereoMode);
    // 交换左右眼：仅翻转分眼选择，不改变 2D 转 3D 的视差方向。
    const int effEye = video_.swapEyes ? (1 - eye) : eye;
    glUniform1f(uEyeQuad_, effEye == 0 ? 0.0f : 1.0f);
    float cropSx = 1.0f, cropSy = 1.0f;
    if (video_.crop169 && rawAspect_ > 0.1f) {
        constexpr float k169 = 16.0f / 9.0f;
        if (rawAspect_ > k169) cropSx = k169 / rawAspect_;
        else cropSy = rawAspect_ / k169;
    }
    glUniform2f(uCropScale_, cropSx, cropSy);
    glUniform2f(uFlip_, video_.flipH ? 1.0f : 0.0f, video_.flipV ? 1.0f : 0.0f);
    glUniform1i(uRotateQ_, video_.rotateQ & 3);
    glUniform3f(uColorGain_, video_.brightness, video_.contrast, 0.0f);
    glUniform1f(uSaturation_, video_.saturation);
    // 色温：6500K 为中性，向暖色增红减蓝，向冷色增蓝减红（近似黑体曲线）。
    const float t = (video_.colorTemp - 6500.0f) / 3500.0f;
    const float clampT = std::max(-1.0f, std::min(1.0f, t));
    glUniform3f(uTempTint_, 1.0f + 0.20f * clampT, 1.0f + 0.02f * clampT, 1.0f - 0.20f * clampT);
    // 2D 转 3D：只对平面 2D 窗口启用（自带立体或球幕片源不做二次偏移）。
    const bool useDepth = depth3dEnabled_ && depthTex_ != 0 && layout.stereoMode == STEREO_2D;
    glUniform1i(uDepth3d_, useDepth ? 1 : 0);
    glUniform1f(uDepthShift_, depthShift_);
    glUniform1f(uDepthConv_, video_.depthConvergence);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, useDepth ? depthTex_ : 0);
    glUniform1i(uDepthTex_, 1);
    glActiveTexture(GL_TEXTURE0);
    if (externalTexture != 0) {
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, externalTexture);
    }
    glUniform1i(uTex_, 0);
    glBindVertexArray(windowVao_);
    glDrawElements(GL_TRIANGLES, windowIndexCount_, GL_UNSIGNED_SHORT, nullptr);
}

void WindowRenderer::setDepth3d(bool enabled, GLuint depthTexture, float shift,
                                float convergence) {
    depth3dEnabled_ = enabled;
    depthTex_ = depthTexture;
    depthShift_ = shift;
}

void WindowRenderer::setVideoParams(const VideoParams& params) {
    video_ = params;
}

float WindowRenderer::adjustAspect(float aspect) {
    rawAspect_ = aspect;
    float out = video_.crop169 ? (16.0f / 9.0f) : aspect;
    if (video_.rotateQ & 1) out = out > 0.01f ? (1.0f / out) : out;
    return out;
}

void WindowRenderer::drawPanorama(const Mat4& viewProj,
                                  const WindowLayout& layout,
                                  int eye,
                                  GLuint externalTexture,
                                  const float texMatrix[16],
                                  bool hasFrame) {
    ensureSphereMesh();
    constexpr float kRadius = 12.0f;
    const Mat4 model = mat4Scale(kRadius, kRadius, kRadius);

    glUseProgram(panoProgram_);
    glUniformMatrix4fv(uViewProjPano_, 1, GL_FALSE, viewProj.m);
    glUniformMatrix4fv(uModelPano_, 1, GL_FALSE, model.m);
    glUniformMatrix4fv(uTexMatrixPano_, 1, GL_FALSE, texMatrix);
    glUniform1f(uHasFramePano_, hasFrame ? 1.0f : 0.0f);
    glUniform1i(uStereoPano_, layout.stereoMode);
    glUniform1f(uEyePano_, eye == 0 ? 0.0f : 1.0f);
    glActiveTexture(GL_TEXTURE0);
    if (externalTexture != 0) {
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, externalTexture);
    }
    glUniform1i(uTexPano_, 0);
    glBindVertexArray(sphereVao_);
    glDrawElements(GL_TRIANGLES, sphereIndexCount_, GL_UNSIGNED_SHORT, nullptr);
}

void WindowRenderer::drawRays(const Mat4& viewProj,
                              const PointerRay rays[2],
                              const bool rayHit[2],
                              const XrVector3f hitPoints[2]) {
    float lineVertices[4 * 3] = {0};
    int lineCount = 0;
    bool anyStale = false;
    for (int hand = 0; hand < 2; ++hand) {
        if (!rays[hand].valid || !rays[hand].visible) continue;
        if (rays[hand].stale) anyStale = true;
        XrVector3f end = rays[hand].origin;
        if (rayHit[hand]) {
            end = hitPoints[hand];
        } else {
            end.x += rays[hand].direction.x * 2.5f;
            end.y += rays[hand].direction.y * 2.5f;
            end.z += rays[hand].direction.z * 2.5f;
        }
        const XrVector3f& start =
                rays[hand].useDrawOrigin ? rays[hand].drawOrigin : rays[hand].origin;
        const float lx = end.x - start.x;
        const float ly = end.y - start.y;
        const float lz = end.z - start.z;
        if (lx * lx + ly * ly + lz * lz < 4e-4f) continue;  // 起点与终点重合，画出来只是个点
        lineVertices[lineCount * 6 + 0] = start.x;
        lineVertices[lineCount * 6 + 1] = start.y;
        lineVertices[lineCount * 6 + 2] = start.z;
        lineVertices[lineCount * 6 + 3] = end.x;
        lineVertices[lineCount * 6 + 4] = end.y;
        lineVertices[lineCount * 6 + 5] = end.z;
        ++lineCount;
    }

    glUseProgram(colorProgram_);
    glUniformMatrix4fv(uViewProjColor_, 1, GL_FALSE, viewProj.m);
    const Mat4 identity = mat4Identity();
    glUniformMatrix4fv(uModelColor_, 1, GL_FALSE, identity.m);
    glBindVertexArray(lineVao_);
    if (lineCount > 0) {
        glBindBuffer(GL_ARRAY_BUFFER, lineVbo_);
        glBufferSubData(GL_ARRAY_BUFFER, 0, lineCount * 6 * sizeof(float), lineVertices);
        if (anyStale) {
            // 降级射线（休眠沿用 / 头部合成）：用亮橙色区分，保证在深色窗口上也能看清
            glUniform4f(uColor_, 1.0f, 0.62f, 0.18f, 1.0f);
        } else {
            glUniform4f(uColor_, 0.25f, 0.72f, 1.0f, 1.0f);
        }
        glDrawArrays(GL_LINES, 0, lineCount * 2);
    }

    // 命中提示不再画白方块：改由 openxr_app 用注视准星（小圆环 + 中心点）绘制，
    // 白方块贴在画面上很像"屏幕脏了一块"，圆环更明确是光标。

    glBindVertexArray(0);
    glUseProgram(0);
}

void WindowRenderer::drawGazePointer(const Mat4& view, const Mat4& projection,
                                     const GazePointer& pointer) {
    if (!pointer.beamVisible && !(pointer.reticleVisible && pointer.reticleAlpha > 0.004f)) {
        return;
    }
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glDisable(GL_DEPTH_TEST);

    if (pointer.beamVisible) {
        const float vertices[6] = {pointer.beamStart.x, pointer.beamStart.y, pointer.beamStart.z,
                                   pointer.beamEnd.x, pointer.beamEnd.y, pointer.beamEnd.z};
        const Mat4 viewProj = mat4Multiply(projection, view);
        const Mat4 identity = mat4Identity();
        glUseProgram(colorProgram_);
        glUniformMatrix4fv(uViewProjColor_, 1, GL_FALSE, viewProj.m);
        glUniformMatrix4fv(uModelColor_, 1, GL_FALSE, identity.m);
        glUniform4f(uColor_, 0.55f, 0.92f, 1.0f, 0.82f * pointer.beamAlpha);
        glBindVertexArray(lineVao_);
        glBindBuffer(GL_ARRAY_BUFFER, lineVbo_);
        glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(vertices), vertices);
        glDrawArrays(GL_LINES, 0, 2);
    }

    if (pointer.reticleVisible && pointer.reticleAlpha > 0.004f) {
        glUseProgram(gazeProgram_);
        glUniformMatrix4fv(uViewGaze_, 1, GL_FALSE, view.m);
        glUniformMatrix4fv(uProjGaze_, 1, GL_FALSE, projection.m);
        glUniform3f(uCenterGaze_, pointer.reticlePos.x, pointer.reticlePos.y,
                    pointer.reticlePos.z);
        glUniform1f(uSizeGaze_, 0.042f);  // 圆环外径约 4.2 cm，2 m 处约 1.2°
        glUniform1f(uAlphaGaze_, pointer.reticleAlpha);
        glUniform1f(uProgressGaze_, pointer.progress);
        glBindVertexArray(quadVao_);
        glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, nullptr);
    }

    glBindVertexArray(0);
    glDisable(GL_BLEND);
    glUseProgram(0);
}

void WindowRenderer::updateHudTexture(GLuint& texture, int width, int height,
                                      const uint8_t* rgba) {
    if (width <= 0 || height <= 0 || rgba == nullptr) return;
    if (texture == 0) {
        glGenTextures(1, &texture);
        hudTexSize_.erase(texture);
    }
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    glBindTexture(GL_TEXTURE_2D, texture);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    auto it = hudTexSize_.find(texture);
    if (it == hudTexSize_.end() || it->second.first != width || it->second.second != height) {
        // 尺寸变化才重建纹理；之后每帧只做子区域更新，帧率提升明显。
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        hudTexSize_[texture] = {width, height};
    } else {
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
    }
    glBindTexture(GL_TEXTURE_2D, 0);
}

void WindowRenderer::updateUiTexture(GLuint& texture, int width, int height,
                                    const uint8_t* bgra) {
    // GLES 核心头文件不导出 GL_BGRA，用扩展里的等值常量（Android GPU 均支持 BGRA8888 上传）。
    constexpr GLenum kGlBgra = 0x80E1;
    if (width <= 0 || height <= 0 || bgra == nullptr) return;
    if (texture == 0) {
        glGenTextures(1, &texture);
        hudTexSize_.erase(texture);
    }
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    glBindTexture(GL_TEXTURE_2D, texture);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    auto it = hudTexSize_.find(texture);
    if (it == hudTexSize_.end() || it->second.first != width || it->second.second != height) {
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, kGlBgra, GL_UNSIGNED_BYTE,
                     bgra);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        hudTexSize_[texture] = {width, height};
    } else {
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, kGlBgra, GL_UNSIGNED_BYTE, bgra);
    }
    glBindTexture(GL_TEXTURE_2D, 0);
}

void WindowRenderer::drawHud(const Mat4& viewProj, const XrVector3f& headPos,
                             const XrQuaternionf& headOri, const HudPlane& plane,
                             GLuint texture, float alpha) {
    if (texture == 0 || alpha <= 0.001f) return;
    const Mat4 model = hudModelMatrix(headPos, headOri, plane);
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glDepthMask(GL_FALSE);
    glDisable(GL_DEPTH_TEST);
    glUseProgram(hudProgram_);
    glUniformMatrix4fv(uViewPropHud_, 1, GL_FALSE, viewProj.m);
    glUniformMatrix4fv(uModelHud_, 1, GL_FALSE, model.m);
    glUniform1f(uAlphaHud_, alpha);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    glBindTexture(GL_TEXTURE_2D, texture);
    glUniform1i(uTexHud_, 0);
    glBindVertexArray(quadVao_);
    glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, nullptr);
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glDisable(GL_BLEND);
    glDepthMask(GL_TRUE);
    glUseProgram(0);
}

void WindowRenderer::drawUiWindow(const Mat4& viewProj, const WindowLayout& layout,
                                  GLuint texture, bool hasFrame) {
    (void)hasFrame;
    if (texture == 0) return;
    // 模型 = 窗口位姿 * 缩放(宽, 高)；quad 顶点为 ±0.5，所以矩阵列直接乘尺寸。
    Mat4 model = windowModelMatrix(layout);
    const float w = layout.width;
    const float h = layout.width / (layout.aspect > 0.01f ? layout.aspect : 1.0f);
    for (int i = 0; i < 3; ++i) model.m[i] *= w;
    for (int i = 4; i < 7; ++i) model.m[i] *= h;
    glUseProgram(hudProgram_);
    glUniformMatrix4fv(uViewPropHud_, 1, GL_FALSE, viewProj.m);
    glUniformMatrix4fv(uModelHud_, 1, GL_FALSE, model.m);
    glUniform1f(uAlphaHud_, 1.0f);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    glBindTexture(GL_TEXTURE_2D, texture);
    glUniform1i(uTexHud_, 0);
    glBindVertexArray(quadVao_);
    glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, nullptr);
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glUseProgram(0);
}

void WindowRenderer::drawScreenBar(const Mat4& viewProj, const WindowLayout& layout,
                                   const ScreenBarLayout& bar, GLuint texture) {
    if (texture == 0) return;
    // 模型 = 窗口位姿 * 局部下移（窗口半高 + gap + 条半高）* 缩放(条宽, 条高)。
    Mat4 model = windowModelMatrix(layout);
    const float windowH = layout.width / (layout.aspect > 0.01f ? layout.aspect : 1.0f);
    const float offsetY = -(windowH * 0.5f + bar.gap + bar.height * 0.5f);
    for (int i = 0; i < 3; ++i) {
        model.m[12 + i] += model.m[4 + i] * offsetY;
    }
    for (int i = 0; i < 3; ++i) model.m[i] *= bar.width;
    for (int i = 4; i < 7; ++i) model.m[i] *= bar.height;

    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glDepthMask(GL_FALSE);
    glDisable(GL_DEPTH_TEST);
    glUseProgram(hudProgram_);
    glUniformMatrix4fv(uViewPropHud_, 1, GL_FALSE, viewProj.m);
    glUniformMatrix4fv(uModelHud_, 1, GL_FALSE, model.m);
    glUniform1f(uAlphaHud_, 1.0f);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    glBindTexture(GL_TEXTURE_2D, texture);
    glUniform1i(uTexHud_, 0);
    glBindVertexArray(quadVao_);
    glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, nullptr);
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glDisable(GL_BLEND);
    glDepthMask(GL_TRUE);
    glEnable(GL_DEPTH_TEST);
    glUseProgram(0);
}
