#pragma once

#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include <unordered_map>
#include <utility>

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
    bool visible = false;  // 手柄在线（aim 姿态可用）即常显
    bool stale = false;    // 手柄休眠时沿用上一帧姿态，绘制时变暗以区分
    bool synthetic = false;  // 连历史姿态都没有时，按头部朝向合成的提示射线
    // 绘制起点：3DoF 手柄的射线起点在眼睛处，画出来会缩成一个点，
    // 因此绘制时改用头前下方的"手部"位置（命中判定仍用 origin）。
    XrVector3f drawOrigin{0.0f, 0.0f, 0.0f};
    bool useDrawOrigin = false;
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

// 固定在头部前方的 HUD 平面（VR 内设置菜单 / 外挂字幕）。
// 双眼共用同一个平面位置，避免近距离视差导致重影；始终正对视线。
struct HudPlane {
    float distance = 1.35f;  // 距头部（米）
    float offsetY = 0.0f;    // 相对视线中心的上移量（米），负值表示偏下
    float width = 1.0f;      // 平面宽度（米）
    float height = 0.60f;    // 平面高度（米）
};

// 观影模式：贴在虚拟大屏下边缘的快捷操作条（拉近/拉远/缩放/回中/播放/菜单）。
// 与窗口同朝向、同一平面，位于窗口下边缘下方 gap 处。
struct ScreenBarLayout {
    float width = 1.4f;    // 条宽（米），随窗口宽度缩放
    float height = 0.19f;  // 条高（米），由纹理宽高比推导
    float gap = 0.07f;     // 与窗口下边缘的间距（米）
};

// 按窗口宽度与纹理宽高比计算快捷条几何。
ScreenBarLayout screenBarLayout(const WindowLayout& layout, float barAspect);

// 由头部姿态构造 HUD 平面的模型矩阵（列向量 = right*width, up*height, forward, center）。
Mat4 hudModelMatrix(const XrVector3f& headPos, const XrQuaternionf& headOri,
                    const HudPlane& plane);

// 射线与头前 HUD 平面求交；返回 true 时 u/v 为左上角原点的归一化坐标（v 向下，与 Canvas 一致）。
bool hudHitTest(const XrVector3f& headPos, const XrQuaternionf& headOri,
                const HudPlane& plane, const PointerRay& ray, float* u, float* v,
                XrVector3f* hitPoint = nullptr);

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

    // 头前 HUD（VR 设置菜单 / 外挂字幕）：RGBA 像素由 Java Canvas 绘制后上传。
    // 需要在渲染线程的 EGL 上下文中调用。
    void updateHudTexture(GLuint& texture, int width, int height, const uint8_t* rgba);
    // 视频连续取帧的高频路径：Bitmap 原始 BGRA 字节直接上传，省掉一次逐像素颜色通道转换。
    void updateUiTexture(GLuint& texture, int width, int height, const uint8_t* bgra);
    void drawHud(const Mat4& viewProj, const XrVector3f& headPos,
                 const XrQuaternionf& headOri, const HudPlane& plane,
                 GLuint texture, float alpha);

    // 2D 界面虚拟大屏（原版 HGhub WebView 软件渲染后上传的纹理），按窗口位置/曲率绘制。
    void drawUiWindow(const Mat4& viewProj, const WindowLayout& layout,
                      GLuint texture, bool hasFrame);

    // 观影模式快捷条：贴在窗口下边缘（与窗口同朝向），RGBA 纹理由 Java Canvas 绘制。
    void drawScreenBar(const Mat4& viewProj, const WindowLayout& layout,
                       const ScreenBarLayout& bar, GLuint texture);

private:
    GLuint compileShader(GLenum type, const char* source);
    GLuint createProgram(const char* vertexSource, const char* fragmentSource);
    void rebuildWindowMesh(const WindowLayout& layout);
    void ensureSphereMesh();

    GLuint quadProgram_ = 0;
    GLuint panoProgram_ = 0;
    GLuint colorProgram_ = 0;
    GLuint gazeProgram_ = 0;
    GLuint hudProgram_ = 0;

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

    // 已上传 HUD/界面纹理的尺寸：尺寸不变时只用 glTexSubImage2D 更新像素，
    // 避免每帧 glTexImage2D 重新分配纹理（视频连续取帧时非常吃驱动开销）。
    std::unordered_map<GLuint, std::pair<int, int>> hudTexSize_;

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

    GLint uViewPropHud_ = -1;
    GLint uModelHud_ = -1;
    GLint uTexHud_ = -1;
    GLint uAlphaHud_ = -1;
};
