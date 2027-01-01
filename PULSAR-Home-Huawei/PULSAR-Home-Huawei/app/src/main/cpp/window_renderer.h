#pragma once

#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include "math_util.h"

// 立体/投影模式，取值与 Java 侧 CastConfig.STEREO_* 一一对应。
enum StereoMode : int {
    STEREO_2D = 0,
    STEREO_HALF_SBS = 1,
    STEREO_FULL_SBS = 2,
    STEREO_HALF_OU = 3,
    STEREO_FULL_OU = 4,
    STEREO_VR180_SBS = 5,
    STEREO_VR180_MONO = 6,
    STEREO_VR360_SBS = 7,
    STEREO_VR360_MONO = 8,
};

inline bool isSbsMode(int mode) {
    return mode == STEREO_HALF_SBS || mode == STEREO_FULL_SBS || mode == STEREO_VR180_SBS ||
           mode == STEREO_VR360_SBS;
}

inline bool isOuMode(int mode) {
    return mode == STEREO_HALF_OU || mode == STEREO_FULL_OU;
}

inline bool isPanoramaMode(int mode) {
    return mode == STEREO_VR180_SBS || mode == STEREO_VR180_MONO || mode == STEREO_VR360_SBS ||
           mode == STEREO_VR360_MONO;
}

// 投屏 / 影院窗口在空间中的布局，对应 PULSAR-Home SpatialWindow 的
// distance / width / curvature / elevation 与立体模式。
struct WindowLayout {
    float distance = 2.0f;       // 窗口中心到原点的距离（米）
    float width = 1.6f;          // 窗口宽度（米），高度由 aspect 推导
    float aspect = 16.0f / 9.0f; // 单眼画面宽高比（宽 / 高）
    float yaw = 0.0f;            // 绕 Y 轴偏航（弧度）
    float elevation = 0.0f;      // 仰角（弧度），正值为抬头方向
    float curvature = 0.0f;      // 曲率 0..1，1 对应半张角 90° 的圆柱面
    int stereoMode = STEREO_2D;
};

struct PointerRay {
    XrVector3f origin{0.0f, 0.0f, 0.0f};
    XrVector3f direction{0.0f, 0.0f, -1.0f};
    bool valid = false;
    bool visible = false;  // 默认隐藏，按住扳机键才显示
};

// 注视操控（PULSAR-Home CTRL_GAZE）的指针：头部视线射线 + 窗口上的驻留圆环。
struct GazePointer {
    bool beamVisible = false;
    XrVector3f beamStart{0.0f, 0.0f, 0.0f};
    XrVector3f beamEnd{0.0f, 0.0f, -1.0f};
    float beamAlpha = 0.82f;
    bool reticleVisible = false;
    XrVector3f reticlePos{0.0f, 0.0f, 0.0f};
    float reticleAlpha = 0.0f;
    float progress = 0.0f;  // 驻留进度 0..1，圆环从正上方顺时针填充
};

// 窗口中心的世界坐标：R_y(yaw) * R_x(elevation) * (0, 0, -distance)。
void windowCenter(const WindowLayout& layout, float* x, float* y, float* z);

// 窗口局部 → 世界：T(center) * R_y(yaw) * R_x(elevation)。网格本身以米为单位构造。
Mat4 windowModelMatrix(const WindowLayout& layout);

// 画面调节参数（对应原 PULSAR-Home HomePrefs 的画面/投屏参数组）。
struct VideoParams {
    bool swapEyes = false;         // 交换左右眼（SBS/OU/VR180/VR360 全部生效）
    bool flipH = false;            // 水平翻转
    bool flipV = false;            // 垂直翻转
    int rotateQ = 0;               // 0..3，顺时针 90° × rotateQ
    bool crop169 = false;          // 16:9 去黑边（原 phoneCrop169）
    float brightness = 1.0f;       // 0.5..1.5
    float contrast = 1.0f;         // 0.5..1.5
    float saturation = 1.0f;       // 0.0..2.0
    float colorTemp = 6500.0f;     // 2700..9000 K
    float depthConvergence = 0.5f; // 2D 转 3D 收敛面（0=近，1=远）
};

// 绘制空间窗口（外部纹理）、全景球面、手柄射线与命中光标。只做 GL 绘制，不涉及 OpenXR 状态。
class WindowRenderer {
public:
    bool init();
    void shutdown();

    // 平面窗口（含 SBS/OU 分眼裁剪）。eye: 0 左眼 / 1 右眼。
    void drawWindow(const Mat4& viewProj,
                    const WindowLayout& layout,
                    int eye,
                    GLuint externalTexture,
                    const float texMatrix[16],
                    bool hasFrame);

    // 2D 转 3D（仅平面 2D 窗口生效）：深度纹理（R8，1=近）与每眼视差幅度 / 收敛面。
    // depthTexture 归调用方（Depth3d）所有，这里只保存引用。
    void setDepth3d(bool enabled, GLuint depthTexture, float shift, float convergence);

    // 画面调节（交换左右眼、翻转/旋转、去黑边、亮度/对比/饱和/色温）。
    void setVideoParams(const VideoParams& params);

    // 按当前画面参数修正窗口宽高比（旋转/去黑边）。
    float adjustAspect(float aspect);

    // VR180 / VR360 全景：内视球面 + 等距柱状（equirect）采样。
    void drawPanorama(const Mat4& viewProj,
                      const WindowLayout& layout,
                      int eye,
                      GLuint externalTexture,
                      const float texMatrix[16],
                      bool hasFrame);

    void drawRays(const Mat4& viewProj,
                  const PointerRay rays[2],
                  const bool rayHit[2],
                  const XrVector3f hitPoints[2]);

    // 注视操控：从头部下方手位发出一条可见光束，并在命中点绘制面向眼睛的
    // 准星圆环（外环 + 中心点 + 驻留进度弧，配色与 PULSAR 的薄荷青准星一致）。
    void drawGazePointer(const Mat4& view, const Mat4& projection, const GazePointer& pointer);

private:
    GLuint compileShader(GLenum type, const char* source);
    GLuint createProgram(const char* vertexSource, const char* fragmentSource);
    void rebuildWindowMesh(const WindowLayout& layout);
    void ensureSphereMesh();

    GLuint quadProgram_ = 0;
    GLuint panoProgram_ = 0;
    GLuint colorProgram_ = 0;
    GLuint gazeProgram_ = 0;

    // 动态窗口网格（按曲率细分的条带）
    GLuint windowVao_ = 0;
    GLuint windowVbo_ = 0;
    GLuint windowEbo_ = 0;
    int windowIndexCount_ = 0;
    float cachedWidth_ = -1.0f;
    float cachedAspect_ = -1.0f;
    float cachedCurvature_ = -1.0f;

    // 全景球面
    GLuint sphereVao_ = 0;
    GLuint sphereVbo_ = 0;
    GLuint sphereEbo_ = 0;
    int sphereIndexCount_ = 0;
    bool sphereReady_ = false;

    // 光标四边形
    GLuint quadVao_ = 0;
    GLuint quadVbo_ = 0;
    GLuint quadEbo_ = 0;

    // 射线
    GLuint lineVao_ = 0;
    GLuint lineVbo_ = 0;

    GLint uViewProjQuad_ = -1;
    GLint uModelQuad_ = -1;
    GLint uTexMatrix_ = -1;
    GLint uTex_ = -1;
    GLint uHasFrame_ = -1;
    GLint uTime_ = -1;
    GLint uEyeQuad_ = -1;
    GLint uStereoQuad_ = -1;
    GLint uDepthTex_ = -1;
    GLint uDepth3d_ = -1;
    GLint uDepthShift_ = -1;
    GLint uDepthConv_ = -1;
    GLint uCropScale_ = -1;
    GLint uFlip_ = -1;
    GLint uRotateQ_ = -1;
    GLint uColorGain_ = -1;
    GLint uSaturation_ = -1;
    GLint uTempTint_ = -1;
    GLuint depthTex_ = 0;
    VideoParams video_;
    bool depth3dEnabled_ = false;
    float depthShift_ = 0.0f;
    float rawAspect_ = 16.0f / 9.0f;

    GLint uViewProjPano_ = -1;
    GLint uTexMatrixPano_ = -1;
    GLint uTexPano_ = -1;
    GLint uHasFramePano_ = -1;
    GLint uTimePano_ = -1;
    GLint uEyePano_ = -1;
    GLint uStereoPano_ = -1;
    GLint uModelPano_ = -1;

    GLint uViewProjColor_ = -1;
    GLint uModelColor_ = -1;
    GLint uColor_ = -1;

    GLint uViewGaze_ = -1;
    GLint uProjGaze_ = -1;
    GLint uCenterGaze_ = -1;
    GLint uSizeGaze_ = -1;
    GLint uAlphaGaze_ = -1;
    GLint uProgressGaze_ = -1;
};
